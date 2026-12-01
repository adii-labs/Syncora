"""
Syncora v1.0.0 — Native Windows Input & Clipboard Engine (Zero Dependencies)
Features:
  - Smooth relative mouse, absolute touch-screen, horizontal & vertical scroll
  - Full 104-key VK support (F1-F12, PrintScreen, Insert, Delete, Home/End, Media)
  - Lossless large-text paste (atomic clipboard paste for >12 chars so zero characters drop!)
  - Full Unicode (Hindi Devanagari + English + Emoji) live keystroke typing via SendInput
"""

import ctypes
import sys
import time
from ctypes import wintypes

IS_WINDOWS = sys.platform == "win32"

VK_MAP = {
    "backspace": 0x08, "tab": 0x09, "enter": 0x0D, "shift": 0x10,
    "ctrl": 0x11, "alt": 0x12, "pause": 0x13, "capslock": 0x14,
    "escape": 0x1B, "esc": 0x1B, "space": 0x20,
    "pgup": 0x21, "pgdn": 0x22, "end": 0x23, "home": 0x24,
    "left": 0x25, "up": 0x26, "right": 0x27, "down": 0x28,
    "prtsc": 0x2C, "printscreen": 0x2C, "insert": 0x2D, "ins": 0x2D,
    "delete": 0x2E, "del": 0x2E, "win": 0x5B, "menu": 0x5D,
    "f1": 0x70, "f2": 0x71, "f3": 0x72, "f4": 0x73,
    "f5": 0x74, "f6": 0x75, "f7": 0x76, "f8": 0x77,
    "f9": 0x78, "f10": 0x79, "f11": 0x7A, "f12": 0x7B,
    "vol_mute": 0xAD, "vol_down": 0xAE, "vol_up": 0xAF,
    "media_next": 0xB0, "media_prev": 0xB1, "media_stop": 0xB2, "media_play": 0xB3,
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

    EXTENDED_VKS = {0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x2C, 0x2D, 0x2E, 0x5B, 0x5D}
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
    def __init__(self):
        self.held_modifiers: set[str] = set()
        self.mock_clipboard = ""
        self.mock_log = []

    def _send_inputs(self, inputs):
        if not IS_WINDOWS or not inputs:
            return
        arr = (INPUT * len(inputs))(*inputs)
        user32.SendInput(len(inputs), ctypes.byref(arr), ctypes.sizeof(INPUT))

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
        nx = max(0.0, min(1.0, float(nx)))
        ny = max(0.0, min(1.0, float(ny)))
        ax, ay = int(nx * 65535), int(ny * 65535)
        if not IS_WINDOWS:
            self.mock_log.append(("touch_abs", round(nx, 3), round(ny, 3), action, button))
            return
        down_flag = MOUSEEVENTF_RIGHTDOWN if button == "right" else MOUSEEVENTF_LEFTDOWN
        up_flag = MOUSEEVENTF_RIGHTUP if button == "right" else MOUSEEVENTF_LEFTUP
        events = []
        m = INPUT(type=INPUT_MOUSE)
        m.mi = MOUSEINPUT(ax, ay, 0, MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE, 0, 0)
        events.append(m)
        if action in ("down", "click", "double"):
            d = INPUT(type=INPUT_MOUSE); d.mi = MOUSEINPUT(ax, ay, 0, down_flag | MOUSEEVENTF_ABSOLUTE, 0, 0); events.append(d)
        if action in ("up", "click", "double"):
            u = INPUT(type=INPUT_MOUSE); u.mi = MOUSEINPUT(ax, ay, 0, up_flag | MOUSEEVENTF_ABSOLUTE, 0, 0); events.append(u)
        if action == "double":
            d2 = INPUT(type=INPUT_MOUSE); d2.mi = MOUSEINPUT(ax, ay, 0, down_flag | MOUSEEVENTF_ABSOLUTE, 0, 0)
            u2 = INPUT(type=INPUT_MOUSE); u2.mi = MOUSEINPUT(ax, ay, 0, up_flag | MOUSEEVENTF_ABSOLUTE, 0, 0)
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
            i = INPUT(type=INPUT_MOUSE); i.mi = MOUSEINPUT(0, 0, 0, down_flag, 0, 0); events.append(i)
        if action in ("up", "click", "double"):
            i = INPUT(type=INPUT_MOUSE); i.mi = MOUSEINPUT(0, 0, 0, up_flag, 0, 0); events.append(i)
        if action == "double":
            i1 = INPUT(type=INPUT_MOUSE); i1.mi = MOUSEINPUT(0, 0, 0, down_flag, 0, 0)
            i2 = INPUT(type=INPUT_MOUSE); i2.mi = MOUSEINPUT(0, 0, 0, up_flag, 0, 0)
            events.extend([i1, i2])
        self._send_inputs(events)

    def mouse_scroll(self, dy: int = 0, dx: int = 0):
        dy, dx = int(dy), int(dx)
        if not IS_WINDOWS:
            self.mock_log.append(("scroll", dx, dy))
            return
        events = []
        if dy != 0:
            i = INPUT(type=INPUT_MOUSE); i.mi = MOUSEINPUT(0, 0, wintypes.DWORD(dy & 0xFFFFFFFF), MOUSEEVENTF_WHEEL, 0, 0); events.append(i)
        if dx != 0:
            i = INPUT(type=INPUT_MOUSE); i.mi = MOUSEINPUT(0, 0, wintypes.DWORD(dx & 0xFFFFFFFF), MOUSEEVENTF_HWHEEL, 0, 0); events.append(i)
        self._send_inputs(events)

    def press_key(self, key_name: str, count: int = 1):
        key_name = key_name.lower().strip()
        vk = VK_MAP.get(key_name)
        if vk is None:
            return
        count = max(1, min(int(count), 60))
        if not IS_WINDOWS:
            self.mock_log.append(("key", key_name, count))
            return
        ext = KEYEVENTF_EXTENDEDKEY if vk in EXTENDED_VKS else 0
        events = []
        for _ in range(count):
            d = INPUT(type=INPUT_KEYBOARD); d.ki = KEYBDINPUT(wVk=vk, wScan=0, dwFlags=ext, time=0, dwExtraInfo=0)
            u = INPUT(type=INPUT_KEYBOARD); u.ki = KEYBDINPUT(wVk=vk, wScan=0, dwFlags=ext | KEYEVENTF_KEYUP, time=0, dwExtraInfo=0)
            events.extend([d, u])
        self._send_inputs(events)


    def key_state(self, key_name: str, state: str = "down"):
        """Press and HOLD (down) or RELEASE (up) a real hardware key (e.g. Alt for Alt+Tab)."""
        k = key_name.lower()
        if state.lower() == "up":
            self.held_modifiers.discard(k)
        else:
            self.held_modifiers.add(k)
        vk = VK_MAP.get(k)
        if not vk or not IS_WINDOWS:
            return
        flags = (KEYEVENTF_KEYUP if state.lower() == "up" else 0) | (KEYEVENTF_EXTENDEDKEY if vk in EXTENDED_VKS else 0)
        inp = INPUT(type=INPUT_KEYBOARD)
        inp.ki = KEYBDINPUT(wVk=vk, wScan=0, dwFlags=flags, time=0, dwExtraInfo=0)
        self._send_inputs([inp])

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
            d = INPUT(type=INPUT_KEYBOARD); d.ki = KEYBDINPUT(wVk=vk, wScan=0, dwFlags=ext, time=0, dwExtraInfo=0); events.append(d)
        for vk in reversed(vks):
            ext = KEYEVENTF_EXTENDEDKEY if vk in EXTENDED_VKS else 0
            u = INPUT(type=INPUT_KEYBOARD); u.ki = KEYBDINPUT(wVk=vk, wScan=0, dwFlags=ext | KEYEVENTF_KEYUP, time=0, dwExtraInfo=0); events.append(u)
        self._send_inputs(events)

    def type_unicode_text(self, text: str):
        if not text:
            return
        # If Ctrl/Alt/Win is held and user typed 1 ASCII char, send real VK press (e.g. Ctrl+C, Win+R)
        if len(text) == 1 and any(m in self.held_modifiers for m in ("ctrl", "alt", "win")):
            ch = text.lower()
            if IS_WINDOWS and ("a" <= ch <= "z" or "0" <= ch <= "9"):
                vk = ord(ch.upper())
                d = INPUT(type=INPUT_KEYBOARD); d.ki = KEYBDINPUT(wVk=vk, wScan=0, dwFlags=0, time=0, dwExtraInfo=0)
                u = INPUT(type=INPUT_KEYBOARD); u.ki = KEYBDINPUT(wVk=vk, wScan=0, dwFlags=KEYEVENTF_KEYUP, time=0, dwExtraInfo=0)
                self._send_inputs([d, u])
                return
        # If Shift is held, apply uppercase to typed text (KEYEVENTF_UNICODE ignores hardware Shift)
        if "shift" in self.held_modifiers:
            text = text.upper()
        """
        Types short live keystrokes via KEYEVENTF_UNICODE, and automatically uses
        atomic Clipboard-Paste (save -> set -> Ctrl+V -> restore) for longer pastes
        (>12 chars or multi-line) so large Hindi/English pastes NEVER drop characters!
        """
        if not text:
            return
        if not IS_WINDOWS:
            self.mock_log.append(("type", text))
            return

        # Lossless fast path for pasted paragraphs / long voice dictation
        if len(text) > 12 or "\n" in text:
            prev_clip = self.get_clipboard()
            if self.set_clipboard(text):
                time.sleep(0.025)
                self.press_hotkey("ctrl+v")
                time.sleep(0.06)
                if prev_clip and prev_clip != text:
                    self.set_clipboard(prev_clip)
                return

        # Per-character Unicode typing for short live typing
        for ch in text:
            if ch == "\r":
                continue
            if ch == "\n":
                self.press_key("enter")
                continue
            if ch == "\t":
                self.press_key("tab")
                continue
            encoded = ch.encode("utf-16-le")
            events = []
            for idx in range(0, len(encoded), 2):
                code_unit = int.from_bytes(encoded[idx:idx + 2], "little")
                d = INPUT(type=INPUT_KEYBOARD); d.ki = KEYBDINPUT(wVk=0, wScan=code_unit, dwFlags=KEYEVENTF_UNICODE, time=0, dwExtraInfo=0)
                u = INPUT(type=INPUT_KEYBOARD); u.ki = KEYBDINPUT(wVk=0, wScan=code_unit, dwFlags=KEYEVENTF_UNICODE | KEYEVENTF_KEYUP, time=0, dwExtraInfo=0)
                events.extend([d, u])
            self._send_inputs(events)
            time.sleep(0.004)

    def get_clipboard(self) -> str:
        if not IS_WINDOWS:
            return self.mock_clipboard
        for _ in range(4):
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
        for _ in range(4):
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

    def is_text_input_focused(self) -> bool:
        """Detect if a text input field / caret or I-beam cursor is active on Windows."""
        if not IS_WINDOWS:
            return False
        try:
            class RECT(ctypes.Structure):
                _fields_ = [("left", ctypes.c_long), ("top", ctypes.c_long),
                            ("right", ctypes.c_long), ("bottom", ctypes.c_long)]
            class GUITHREADINFO(ctypes.Structure):
                _fields_ = [
                    ("cbSize", wintypes.DWORD),
                    ("flags", wintypes.DWORD),
                    ("hwndActive", wintypes.HWND),
                    ("hwndFocus", wintypes.HWND),
                    ("hwndCapture", wintypes.HWND),
                    ("hwndMenuOwner", wintypes.HWND),
                    ("hwndMoveSize", wintypes.HWND),
                    ("hwndCaret", wintypes.HWND),
                    ("rcCaret", RECT),
                ]
            gti = GUITHREADINFO()
            gti.cbSize = ctypes.sizeof(GUITHREADINFO)
            if user32.GetGUIThreadInfo(0, ctypes.byref(gti)):
                # GUI_CARETBLINKING = 0x1 or active caret handle with non-zero rect
                if (gti.flags & 0x1) and gti.hwndCaret:
                    return True
            class POINT(ctypes.Structure):
                _fields_ = [("x", ctypes.c_long), ("y", ctypes.c_long)]
            class CURSORINFO(ctypes.Structure):
                _fields_ = [("cbSize", wintypes.DWORD), ("flags", wintypes.DWORD),
                            ("hCursor", wintypes.HANDLE), ("ptScreenPos", POINT)]
            ci = CURSORINFO()
            ci.cbSize = ctypes.sizeof(CURSORINFO)
            if user32.GetCursorInfo(ctypes.byref(ci)):
                ibeam = user32.LoadCursorW(0, 32513)  # IDC_IBEAM
                if ci.hCursor and ibeam and ci.hCursor == ibeam:
                    return True
        except Exception:
            pass
        return False
