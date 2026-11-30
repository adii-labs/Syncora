"""
Syncora v1.0.0 — Multi-Monitor Live PC Screen Capture & Secondary Monitor Streamer
Supports:
  - Enumerating all Windows monitors (Primary + Secondary / Virtual Display Driver IDD)
  - Capturing any specific monitor (monitor=0 Primary, monitor=1 Secondary, etc.)
    for both Touch-Screen Mode and Secondary / Backup Monitor Mode
  - Synthetic preview frames on headless Linux for automated testing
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


def list_monitors() -> list[dict]:
    """Return list of connected Windows displays (including Virtual 2nd Monitor IDD)."""
    if not IS_WINDOWS:
        return [
            {"index": 0, "name": "Primary Display (1920x1080)", "left": 0, "top": 0, "right": 1920, "bottom": 1080, "primary": True},
            {"index": 1, "name": "Virtual 2nd Monitor (Demo)", "left": 1920, "top": 0, "right": 3840, "bottom": 1080, "primary": False},
        ]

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
    return monitors


def capture_screen_jpeg(max_width: int = 1280, quality: int = 62, monitor: int = 0) -> bytes:
    """Capture specified PC monitor (0=Primary, 1=Secondary/Virtual) as JPEG bytes."""
    if not HAS_PIL:
        return b""

    if IS_WINDOWS:
        try:
            mons = list_monitors()
            m = mons[monitor] if 0 <= monitor < len(mons) else mons[0]
            bbox = (m["left"], m["top"], m["right"], m["bottom"])
            img = ImageGrab.grab(bbox=bbox, all_screens=True)
        except Exception:
            try:
                img = ImageGrab.grab(all_screens=False)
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

    w, h = img.size
    if w > max_width:
        ratio = max_width / float(w)
        img = img.resize((max_width, max(1, int(h * ratio))), Image.BILINEAR)

    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=max(25, min(90, int(quality))), optimize=False)
    return buf.getvalue()
