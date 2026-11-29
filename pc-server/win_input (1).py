"""
Syncora — Native Windows Input & Clipboard Engine (v3.0 — Zero Dependencies)
Uses ctypes + user32.dll/kernel32.dll for smooth mouse, absolute touch-screen
coordinates, full Unicode (Hindi Devanagari + English + Emoji) typing,
hotkeys, and clipboard sync.
Falls back to a clean mock backend on non-Windows OS for automated testing.
"""

import ctypes
import sys
import time
from ctypes import wintypes

IS_WINDOWS = sys.platform == "win32"

VK_MAP = {
    "backspace": 0x08, "tab": 0x09, "enter": 0x0D, "shift": 0x10,
    "ctrl": 0x11, "alt": 0x12, "escape": 0x1B, "esc": 0x1B,
    "space": 0x20, "pgup": 0x21, "pgdn": 0x22, "end": 0x23,
    "home": 0x24, "left": 0x25, "up": 0x26, "right": 0x27,
    "down": 0x28, "delete": 0x2E, "win": 0x5B,
    "f1": 0x70, "f2": 0x71, "f3": 0x72, "f4": 0x73,
    "f5": 0x74, "f11": 0x7A, "f12": 0x7B,
    "vol_mute": 0xAD, "vol_down": 0xAE, "vol_up": 0xAF,
    "media_next": 0xB0, "media_prev": 0xB1, "media_play": 0xB3,
}
for _c in "abcdefghijklmnopqrstuvwxyz0123456789":
    VK_MAP[_c] = ord(_c.upper())


if IS_WINDOWS:
    user32 = ctypes.windll.user32
    kernel32 = ctypes.windll.kernel32
    try:
        user32.SetProcessDPIAware()
    except Exception:
        pass

    INPUT_MOUSE = 0
    INPUT_KEYBOARD = 1

    MOUSEEVENTF_MOVE = 0x0001
    MOUSEEVENTF_LEFTDOWN = 0x0002
    MOUSEEVENTF_LEFTUP = 0x0004
    MOUSEEVENTF_RIGHTDOWN = 0x0008
    MOUSEEVENTF_RIGHTUP = 0x0010
    MOUSEEVENTF_MIDDLEDOWN = 0x0020
    MOUSEEVENTF_MIDDLEUP = 0x0040
    MOUSEEVENTF_WHEEL = 0x0800
    MOUSEEVENTF_HWHEEL = 0x01000
    MOUSEEVENTF_ABSOLUTE = 0x8000

    KEYEVENTF_EXTENDEDKEY = 0x0001
    KEYEVENTF_KEYUP = 0x0002
    KEYEVENTF_UNICODE = 0x0004

    EXTENDED_VKS = {0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x2E, 0x5B}
    ULONG_PTR = ctypes.c_uint64 if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_uint32

    class MOUSEINPUT(ctypes.Structure):
        _fields_ = [
            ("dx", wintypes.LONG), ("dy", wintypes.LONG),
            ("mouseData", wintypes.DWORD), ("dwFlags", wintypes.DWORD),
            ("time", wintypes.DWORD), ("dwExtraInfo", ULONG_PTR),
        ]

    class KEYBDINPUT(ctypes.Structure):
        _fields_ = [
            ("wVk", wintypes.WORD), ("wScan", wintypes.WORD),
            ("dwFlags", wintypes.DWORD), ("time", wintypes.DWORD),
            ("dwExtraInfo", ULONG_PTR),
        ]

    class HARDWAREINPUT(ctypes.Structure):
        _fields_ = [("uMsg", wintypes.DWORD), ("wParamL", wintypes.WORD), ("wParamH", wintypes.WORD)]

    class _INPUT_UNION(ctypes.Union):
        _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]

    class INPUT(ctypes.Structure):
        _anonymous_ = ("u",)
        _fields_ = [("type", wintypes.DWORD), ("u", _INPUT_UNION)]

    CF_UNICODETEXT = 13
    GMEM_MOVEABLE = 0x0002

    user32.OpenClipboard.argtypes = [wintypes.HWND]
    user32.OpenClipboard.restype = wintypes.BOOL
    user32.CloseClipboard.restype = wintypes.BOOL
    user32.EmptyClipboard.restype = wintypes.BOOL
    user32.GetClipboardData.argtypes = [wintypes.UINT]
    user32.GetClipboardData.restype = wintypes.HANDLE
    user32.SetClipboardData.argtypes = [wintypes.UINT, wintypes.HANDLE]
    user32.SetClipboardData.restype = wintypes.HANDLE
    kernel32.GlobalAlloc.argtypes = [wintypes.UINT, ctypes.c_size_t]
    kernel32.GlobalAlloc.restype = wintypes.HGLOBAL
    kernel32.GlobalLock.argtypes = [wintypes.HGLOBAL]
    kernel32.GlobalLock.restype = ctypes.c_void_p
    kernel32.GlobalUnlock.argtypes = [wintypes.HGLOBAL]
    kernel32.GlobalUnlock.restype = wintypes.BOOL


class SyncoraInputEngine:
    """Handles Windows mouse, absolute touch-screen, Unicode typing, hotkeys & clipboard."""

    def __init__(self):
        self.mock_clipboard = ""
        self.mock_log = []

    def _send_inputs(self, inputs):
        if not IS_WINDOWS or not inputs:
            return
        arr = (INPUT * len(inputs))(*inputs)
        user32.SendInput(len(inputs), ctypes.byref(arr), ctypes.sizeof(INPUT))

    # ---------------- Mouse / Trackpad ----------------
    def move_mouse(self, dx: int, dy: int):
        dx, dy = int(dx), int(dy)
        if dx == 0 and dy == 0:
            return
        if not IS_WINDOWS:
            self.mock_log.append(("move", dx, dy))
            return
        inp = INPUT(type=INPUT_MOUSE)
        inp.mi = MOUSEINPUT(dx=dx, dy=dy, mouseData=0, dwFlags=MOUSEEVENTF_MOVE, time=0, dwExtraInfo=0)
        self._send_inputs([inp])

    def touch_absolute(self, nx: float, ny: float, action: str = "move", button: str = "left"):
        """Map normalized (0.0..1.0) touch coordinates from Phone Touch-Screen directly onto PC screen."""
        nx = max(0.0, min(1.0, float(nx)))
        ny = max(0.0, min(1.0, float(ny)))
        ax = int(nx * 65535)
        ay = int(ny * 65535)
        if not IS_WINDOWS:
            self.mock_log.append(("touch_abs", round(nx, 3), round(ny, 3), action, button))
            return

        down_flag = MOUSEEVENTF_RIGHTDOWN if button == "right" else MOUSEEVENTF_LEFTDOWN
        up_flag = MOUSEEVENTF_RIGHTUP if button == "right" else MOUSEEVENTF_LEFTUP
        events = []

        move_inp = INPUT(type=INPUT_MOUSE)
        move_inp.mi = MOUSEINPUT(ax, ay, 0, MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE, 0, 0)
        events.append(move_inp)

        if action in ("down", "click", "double"):
            d = INPUT(type=INPUT_MOUSE)
            d.mi = MOUSEINPUT(ax, ay, 0, down_flag | MOUSEEVENTF_ABSOLUTE, 0, 0)
            events.append(d)
        if action in ("up", "click", "double"):
            u = INPUT(type=INPUT_MOUSE)
            u.mi = MOUSEINPUT(ax, ay, 0, up_flag | MOUSEEVENTF_ABSOLUTE, 0, 0)
            events.append(u)
        if action == "double":
            d2 = INPUT(type=INPUT_MOUSE)
            d2.mi = MOUSEINPUT(ax, ay, 0, down_flag | MOUSEEVENTF_ABSOLUTE, 0, 0)
            u2 = INPUT(type=INPUT_MOUSE)
            u2.mi = MOUSEINPUT(ax, ay, 0, up_flag | MOUSEEVENTF_ABSOLUTE, 0, 0)
            events.extend([d2, u2])
        self._send_inputs(events)

    def mouse_button(self, button: str = "left", action: str = "click"):
        if not IS_WINDOWS:
            self.mock_log.append(("mouse", button, action))
            return
        down_flag, up_flag = {
            "left": (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP),
            "right": (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP),
            "middle": (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP),
        }.get(button, (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP))

        events = []
        if action in ("down", "click", "double"):
            i = INPUT(type=INPUT_MOUSE)
            i.mi = MOUSEINPUT(0, 0, 0, down_flag, 0, 0)
            events.append(i)
        if action in ("up", "click", "double"):
            i = INPUT(type=INPUT_MOUSE)
            i.mi = MOUSEINPUT(0, 0, 0, up_flag, 0, 0)
            events.append(i)
        if action == "double":
            i1 = INPUT(type=INPUT_MOUSE)
            i1.mi = MOUSEINPUT(0, 0, 0, down_flag, 0, 0)
            i2 = INPUT(type=INPUT_MOUSE)
            i2.mi = MOUSEINPUT(0, 0, 0, up_flag, 0, 0)
            events.extend([i1, i2])
        self._send_inputs(events)

    def mouse_scroll(self, dy: int = 0, dx: int = 0):
        dy, dx = int(dy), int(dx)
        if not IS_WINDOWS:
            self.mock_log.append(("scroll", dx, dy))
            return
        events = []
        if dy != 0:
            i = INPUT(type=INPUT_MOUSE)
            i.mi = MOUSEINPUT(0, 0, wintypes.DWORD(dy & 0xFFFFFFFF), MOUSEEVENTF_WHEEL, 0, 0)
            events.append(i)
        if dx != 0:
            i = INPUT(type=INPUT_MOUSE)
            i.mi = MOUSEINPUT(0, 0, wintypes.DWORD(dx & 0xFFFFFFFF), MOUSEEVENTF_HWHEEL, 0, 0)
            events.append(i)
        self._send_inputs(events)

    # ---------------- Keyboard & Unicode Voice Typing ----------------
    def press_key(self, key_name: str, count: int = 1):
        key_name = key_name.lower().strip()
        vk = VK_MAP.get(key_name)
        if vk is None:
            return
        count = max(1, min(int(count), 50))
        if not IS_WINDOWS:
            self.mock_log.append(("key", key_name, count))
            return
        ext = KEYEVENTF_EXTENDEDKEY if vk in EXTENDED_VKS else 0
        events = []
        for _ in range(count):
            d = INPUT(type=INPUT_KEYBOARD)
            d.ki = KEYBDINPUT(wVk=vk, wScan=0, dwFlags=ext, time=0, dwExtraInfo=0)
            u = INPUT(type=INPUT_KEYBOARD)
            u.ki = KEYBDINPUT(wVk=vk, wScan=0, dwFlags=ext | KEYEVENTF_KEYUP, time=0, dwExtraInfo=0)
            events.extend([d, u])
        self._send_inputs(events)

    def press_hotkey(self, combo: str):
        parts = [p.strip().lower() for p in combo.split("+") if p.strip()]
        vks = [VK_MAP[p] for p in parts if p in VK_MAP]
        if not vks:
            return
        if not IS_WINDOWS:
            self.mock_log.append(("hotkey", combo))
            return
        events = []
        for vk in vks:
            ext = KEYEVENTF_EXTENDEDKEY if vk in EXTENDED_VKS else 0
            d = INPUT(type=INPUT_KEYBOARD)
            d.ki = KEYBDINPUT(wVk=vk, wScan=0, dwFlags=ext, time=0, dwExtraInfo=0)
            events.append(d)
        for vk in reversed(vks):
            ext = KEYEVENTF_EXTENDEDKEY if vk in EXTENDED_VKS else 0
            u = INPUT(type=INPUT_KEYBOARD)
            u.ki = KEYBDINPUT(wVk=vk, wScan=0, dwFlags=ext | KEYEVENTF_KEYUP, time=0, dwExtraInfo=0)
            events.append(u)
        self._send_inputs(events)

    def type_unicode_text(self, text: str):
        if not text:
            return
        if not IS_WINDOWS:
            self.mock_log.append(("type", text))
            return
        events = []
        for ch in text:
            if ch == "\r":
                continue
            if ch == "\n":
                d = INPUT(type=INPUT_KEYBOARD)
                d.ki = KEYBDINPUT(wVk=0x0D, wScan=0, dwFlags=0, time=0, dwExtraInfo=0)
                u = INPUT(type=INPUT_KEYBOARD)
                u.ki = KEYBDINPUT(wVk=0x0D, wScan=0, dwFlags=KEYEVENTF_KEYUP, time=0, dwExtraInfo=0)
                events.extend([d, u])
                continue
            if ch == "\t":
                d = INPUT(type=INPUT_KEYBOARD)
                d.ki = KEYBDINPUT(wVk=0x09, wScan=0, dwFlags=0, time=0, dwExtraInfo=0)
                u = INPUT(type=INPUT_KEYBOARD)
                u.ki = KEYBDINPUT(wVk=0x09, wScan=0, dwFlags=KEYEVENTF_KEYUP, time=0, dwExtraInfo=0)
                events.extend([d, u])
                continue
            encoded = ch.encode("utf-16-le")
            for idx in range(0, len(encoded), 2):
                code_unit = int.from_bytes(encoded[idx:idx + 2], "little")
                d = INPUT(type=INPUT_KEYBOARD)
                d.ki = KEYBDINPUT(wVk=0, wScan=code_unit, dwFlags=KEYEVENTF_UNICODE, time=0, dwExtraInfo=0)
                u = INPUT(type=INPUT_KEYBOARD)
                u.ki = KEYBDINPUT(wVk=0, wScan=code_unit, dwFlags=KEYEVENTF_UNICODE | KEYEVENTF_KEYUP, time=0, dwExtraInfo=0)
                events.extend([d, u])
        chunk_size = 64
        for i in range(0, len(events), chunk_size):
            self._send_inputs(events[i:i + chunk_size])
            if i + chunk_size < len(events):
                time.sleep(0.005)

    # ---------------- Two-Way Clipboard ----------------
    def get_clipboard(self) -> str:
        if not IS_WINDOWS:
            return self.mock_clipboard
        for _ in range(3):
            if user32.OpenClipboard(None):
                try:
                    handle = user32.GetClipboardData(CF_UNICODETEXT)
                    if not handle:
                        return ""
                    ptr = kernel32.GlobalLock(handle)
                    if not ptr:
                        return ""
                    try:
                        return ctypes.wstring_at(ptr)
                    finally:
                        kernel32.GlobalUnlock(handle)
                finally:
                    user32.CloseClipboard()
            time.sleep(0.02)
        return ""

    def set_clipboard(self, text: str) -> bool:
        if not IS_WINDOWS:
            self.mock_clipboard = text
            self.mock_log.append(("clipboard_set", text))
            return True
        data = (text + "\x00").encode("utf-16-le")
        for _ in range(3):
            if user32.OpenClipboard(None):
                try:
                    user32.EmptyClipboard()
                    h_mem = kernel32.GlobalAlloc(GMEM_MOVEABLE, len(data))
                    if not h_mem:
                        return False
                    ptr = kernel32.GlobalLock(h_mem)
                    if not ptr:
                        return False
                    try:
                        ctypes.memmove(ptr, data, len(data))
                    finally:
                        kernel32.GlobalUnlock(h_mem)
                    user32.SetClipboardData(CF_UNICODETEXT, h_mem)
                    return True
                finally:
                    user32.CloseClipboard()
            time.sleep(0.02)
        return False
