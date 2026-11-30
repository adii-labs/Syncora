"""
Syncora v1.0.0 — Ultra-Fast Multi-Monitor PC Screen Capture Engine
Speed hierarchy on Windows:
  1. mss (if installed) -> ~5-10ms per frame
  2. Native Windows GDI BitBlt via ctypes (zero dependencies!) -> ~12-18ms per frame
  3. Pillow ImageGrab fallback
Caches monitor bounds for 3 seconds to avoid repeated EnumDisplayMonitors overhead.
"""

import ctypes
import io
import sys
import time
from ctypes import wintypes

IS_WINDOWS = sys.platform == "win32"

try:
    from PIL import Image, ImageDraw, ImageGrab
    HAS_PIL = True
except ImportError:
    HAS_PIL = False

try:
    import mss
    HAS_MSS = True
except ImportError:
    HAS_MSS = False

_MON_CACHE: list[dict] = []
_MON_CACHE_TS: float = 0.0
_MSS_SCT = None


def list_monitors(force: bool = False) -> list[dict]:
    """Return list of connected Windows displays (cached 3s for speed)."""
    global _MON_CACHE, _MON_CACHE_TS
    now = time.time()
    if not force and _MON_CACHE and (now - _MON_CACHE_TS < 3.0):
        return _MON_CACHE

    if not IS_WINDOWS:
        _MON_CACHE = [
            {"index": 0, "name": "Primary Display (1920x1080)", "left": 0, "top": 0, "right": 1920, "bottom": 1080, "primary": True},
            {"index": 1, "name": "Virtual 2nd Monitor (Demo)", "left": 1920, "top": 0, "right": 3840, "bottom": 1080, "primary": False},
        ]
        _MON_CACHE_TS = now
        return _MON_CACHE

    monitors = []
    try:
        user32 = ctypes.windll.user32

        class RECT(ctypes.Structure):
            _fields_ = [("left", wintypes.LONG), ("top", wintypes.LONG), ("right", wintypes.LONG), ("bottom", wintypes.LONG)]

        MonitorEnumProc = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HMONITOR, wintypes.HDC, ctypes.POINTER(RECT), wintypes.LPARAM)

        def _cb(hmon, hdc, lprect, lparam):
            r = lprect.contents
            idx = len(monitors)
            w, h = r.right - r.left, r.bottom - r.top
            is_prim = (r.left == 0 and r.top == 0)
            monitors.append({
                "index": idx,
                "name": f"Monitor {idx + 1} ({w}x{h}){' [Primary]' if is_prim else ' [Extended]'}",
                "left": r.left, "top": r.top, "right": r.right, "bottom": r.bottom,
                "primary": is_prim,
            })
            return True

        user32.EnumDisplayMonitors(None, None, MonitorEnumProc(_cb), 0)
    except Exception:
        pass

    if not monitors:
        monitors.append({"index": 0, "name": "Primary Display", "left": 0, "top": 0, "right": 1920, "bottom": 1080, "primary": True})
    _MON_CACHE = monitors
    _MON_CACHE_TS = now
    return monitors


def _grab_win_gdi(left: int, top: int, width: int, height: int):
    """Fast native Windows GDI BitBlt screen capture (~12ms, zero extra packages)."""
    user32 = ctypes.windll.user32
    gdi32 = ctypes.windll.gdi32
    hdc_scr = user32.GetDC(0)
    hdc_mem = gdi32.CreateCompatibleDC(hdc_scr)
    hbmp = gdi32.CreateCompatibleBitmap(hdc_scr, width, height)
    old_bmp = gdi32.SelectObject(hdc_mem, hbmp)
    SRCCOPY = 0x00CC0020
    CAPTUREBLT = 0x40000000
    gdi32.BitBlt(hdc_mem, 0, 0, width, height, hdc_scr, left, top, SRCCOPY | CAPTUREBLT)

    class BITMAPINFOHEADER(ctypes.Structure):
        _fields_ = [
            ("biSize", wintypes.DWORD), ("biWidth", wintypes.LONG), ("biHeight", wintypes.LONG),
            ("biPlanes", wintypes.WORD), ("biBitCount", wintypes.WORD), ("biCompression", wintypes.DWORD),
            ("biSizeImage", wintypes.DWORD), ("biXPelsPerMeter", wintypes.LONG),
            ("biYPelsPerMeter", wintypes.LONG), ("biClrUsed", wintypes.DWORD), ("biClrImportant", wintypes.DWORD),
        ]

    bmi = BITMAPINFOHEADER()
    bmi.biSize = ctypes.sizeof(BITMAPINFOHEADER)
    bmi.biWidth = width
    bmi.biHeight = -height  # top-down DIB
    bmi.biPlanes = 1
    bmi.biBitCount = 32
    bmi.biCompression = 0  # BI_RGB

    buf = ctypes.create_string_buffer(width * height * 4)
    gdi32.GetDIBits(hdc_mem, hbmp, 0, height, buf, ctypes.byref(bmi), 0)

    gdi32.SelectObject(hdc_mem, old_bmp)
    gdi32.DeleteObject(hbmp)
    gdi32.DeleteDC(hdc_mem)
    user32.ReleaseDC(0, hdc_scr)
    return Image.frombuffer("RGB", (width, height), buf, "raw", "BGRX", 0, 1)


def capture_screen_jpeg(max_width: int = 1440, quality: int = 78, monitor: int = 0) -> bytes:
    """Capture specified PC monitor (0=Primary, 1=Secondary) as crisp low-latency JPEG."""
    global _MSS_SCT
    if not HAS_PIL:
        return b""

    img = None
    if IS_WINDOWS:
        mons = list_monitors()
        m = mons[monitor] if 0 <= monitor < len(mons) else mons[0]
        left, top = m["left"], m["top"]
        w, h = max(1, m["right"] - left), max(1, m["bottom"] - top)

        if HAS_MSS:
            try:
                if _MSS_SCT is None:
                    _MSS_SCT = mss.mss()
                raw = _MSS_SCT.grab({"left": left, "top": top, "width": w, "height": h})
                img = Image.frombytes("RGB", raw.size, raw.bgra, "raw", "BGRX")
            except Exception:
                img = None

        if img is None:
            try:
                img = _grab_win_gdi(left, top, w, h)
            except Exception:
                img = None

        if img is None:
            try:
                img = ImageGrab.grab(bbox=(left, top, m["right"], m["bottom"]), all_screens=True)
            except Exception:
                img = Image.new("RGB", (960, 540), (15, 23, 42))
    else:
        img = Image.new("RGB", (960, 540), (7, 11, 20))
        draw = ImageDraw.Draw(img)
        draw.rectangle([20, 20, 940, 520], outline=(6, 182, 212), width=3)
        label = "Primary Display" if monitor == 0 else f"Secondary / 2nd Monitor #{monitor + 1}"
        draw.text((48, 48), f"Syncora v1.0.0 | {label} | {time.strftime('%H:%M:%S')}", fill=(56, 189, 248))

    if img.mode != "RGB":
        img = img.convert("RGB")

    iw, ih = img.size
    if iw > max_width:
        ratio = max_width / float(iw)
        img = img.resize((max_width, max(1, int(ih * ratio))), Image.BILINEAR)

    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=max(40, min(92, int(quality))), optimize=False)
    return buf.getvalue()
