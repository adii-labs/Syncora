"""
Syncora v1.0.0 — Sleek Dark Syncora-Themed Windows Notification Popup Engine
Shows always-on-top rounded corner popups above ANY app/tab (zero browser needed)
matching the Syncora dark glass aesthetic (#0d1322 + #38bdf8 cyan accent),
accompanied by the native Windows notification sound.
Safely no-ops on non-Windows or headless environments.
"""

import queue
import sys
import threading

IS_WINDOWS = sys.platform == "win32"


def _play_windows_sound():
    if not IS_WINDOWS:
        return
    try:
        import winsound
        winsound.PlaySound("SystemNotification", winsound.SND_ALIAS | winsound.SND_ASYNC)
    except Exception:
        try:
            import winsound
            winsound.MessageBeep(winsound.MB_ICONASTERISK)
        except Exception:
            pass


def _apply_win11_rounded(hwnd: int):
    """Apply native Windows 11 rounded corners (DWMWA_WINDOW_CORNER_PREFERENCE=33)."""
    if not IS_WINDOWS or not hwnd:
        return
    try:
        import ctypes
        DWMWA_WINDOW_CORNER_PREFERENCE = 33
        DWMWCP_ROUND = ctypes.c_int(2)
        ctypes.windll.dwmapi.DwmSetWindowAttribute(
            hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, ctypes.byref(DWMWCP_ROUND), ctypes.sizeof(DWMWCP_ROUND)
        )
    except Exception:
        pass


class SyncoraWinNotifier:
    """Thread-safe native Syncora-styled Windows corner popup manager."""

    def __init__(self):
        self._q: queue.Queue = queue.Queue()
        self._started = False
        self._lock = threading.Lock()
        self._windows: dict[str, object] = {}

    def _ensure_thread(self):
        if not IS_WINDOWS:
            return
        with self._lock:
            if self._started:
                return
            self._started = True
            t = threading.Thread(target=self._tk_loop, name="SyncoraPopupUI", daemon=True)
            t.start()

    def show_pair_request(self, req_id: str, device_name: str, ip: str, method: str, on_result):
        _play_windows_sound()
        if not IS_WINDOWS:
            return
        self._ensure_thread()
        self._q.put(("pair", req_id, device_name, ip, method, on_result))

    def show_otp_code(self, req_id: str, device_name: str, code: str, on_dismiss):
        _play_windows_sound()
        if not IS_WINDOWS:
            return
        self._ensure_thread()
        self._q.put(("otp", req_id, device_name, code, on_dismiss))

    def show_toast(self, title: str, message: str, accent: str = "#38bdf8", duration_ms: int = 4200):
        _play_windows_sound()
        if not IS_WINDOWS:
            return
        self._ensure_thread()
        self._q.put(("toast", title, message, accent, duration_ms))

    def close_popup(self, req_id: str):
        if not IS_WINDOWS or not self._started or not req_id:
            return
        self._q.put(("close", req_id))

    def _tk_loop(self):
        try:
            import tkinter as tk
        except Exception:
            return

        root = tk.Tk()
        root.withdraw()
        BG = "#0d1322"
        SURFACE = "#161f33"
        BORDER = "#24324d"
        TEXT = "#f8fafc"
        MUTED = "#8e9bb0"
        CYAN = "#38bdf8"
        GREEN = "#34d399"
        RED = "#f87171"

        def _make_card(w: int, h: int, accent: str, key: str = ""):
            if key and key in self._windows:
                try:
                    self._windows.pop(key).destroy()
                except Exception:
                    pass
            win = tk.Toplevel(root)
            win.overrideredirect(True)
            win.attributes("-topmost", True)
            try:
                win.attributes("-alpha", 0.97)
            except Exception:
                pass
            win.configure(bg=BORDER)

            sw = win.winfo_screenwidth()
            sh = win.winfo_screenheight()
            x = sw - w - 20
            # Stack slightly if another popup is visible
            offset = len(self._windows) * (h + 12)
            y = max(24, sh - h - 62 - offset)
            win.geometry(f"{w}x{h}+{x}+{y}")

            inner = tk.Frame(win, bg=BG)
            inner.place(x=1, y=1, width=w - 2, height=h - 2)
            tk.Frame(inner, bg=accent, height=3).pack(fill="x", side="top")

            win.update_idletasks()
            try:
                import ctypes
                hwnd = ctypes.windll.user32.GetParent(win.winfo_id()) or win.winfo_id()
                _apply_win11_rounded(hwnd)
            except Exception:
                pass
            if key:
                self._windows[key] = win
            return win, inner

        def _destroy(win, key: str = ""):
            if key and self._windows.get(key) is win:
                self._windows.pop(key, None)
            try:
                win.destroy()
            except Exception:
                pass

        def _poll():
            while True:
                try:
                    item = self._q.get_nowait()
                except queue.Empty:
                    break
                kind = item[0]
                if kind == "close":
                    key = item[1]
                    w = self._windows.pop(key, None)
                    if w is not None:
                        try:
                            w.destroy()
                        except Exception:
                            pass
                elif kind == "toast":
                    _, title, msg, accent, dur = item
                    tkey = f"toast_{id(item)}"
                    win, inner = _make_card(340, 88, accent, tkey)
                    hdr = tk.Frame(inner, bg=BG)
                    hdr.pack(fill="x", padx=16, pady=(12, 2))
                    tk.Label(hdr, text="●  SYNCORA", fg=accent, bg=BG, font=("Segoe UI", 8, "bold")).pack(side="left")
                    close_lbl = tk.Label(hdr, text="✕", fg=MUTED, bg=BG, font=("Segoe UI", 9), cursor="hand2")
                    close_lbl.pack(side="right")
                    close_lbl.bind("<Button-1>", lambda _e, w=win, k=tkey: _destroy(w, k))
                    tk.Label(inner, text=title, fg=TEXT, bg=BG, font=("Segoe UI", 11, "bold"), anchor="w").pack(fill="x", padx=16)
                    tk.Label(inner, text=msg, fg=MUTED, bg=BG, font=("Segoe UI", 9), anchor="w").pack(fill="x", padx=16, pady=(1, 8))
                    win.after(dur, lambda w=win, k=tkey: _destroy(w, k))

                elif kind == "pair":
                    _, req_id, dev, ip, method, on_res = item
                    win, inner = _make_card(360, 168, CYAN, req_id)
                    answered = [False]

                    def _finish(approved: bool, w=win, k=req_id, cb=on_res, flag=answered):
                        if flag[0]:
                            return
                        flag[0] = True
                        _destroy(w, k)
                        try:
                            cb(approved)
                        except Exception:
                            pass

                    tk.Label(inner, text="●  SYNCORA  •  CONNECTION REQUEST", fg=CYAN, bg=BG, font=("Segoe UI", 8, "bold"), anchor="w").pack(fill="x", padx=18, pady=(14, 4))
                    tk.Label(inner, text=dev, fg=TEXT, bg=BG, font=("Segoe UI", 13, "bold"), anchor="w").pack(fill="x", padx=18)
                    tk.Label(inner, text=f"{ip}  •  via {method.upper()}", fg=MUTED, bg=BG, font=("Segoe UI", 9), anchor="w").pack(fill="x", padx=18, pady=(2, 14))

                    btn_row = tk.Frame(inner, bg=BG)
                    btn_row.pack(fill="x", padx=18, pady=(4, 14))
                    cancel_btn = tk.Button(
                        btn_row, text="Cancel", command=lambda: _finish(False),
                        bg="#2a1922", fg=RED, activebackground="#3b1f2d", activeforeground=RED,
                        relief="flat", bd=0, font=("Segoe UI", 10, "bold"), pady=8, cursor="hand2"
                    )
                    cancel_btn.pack(side="left", expand=True, fill="x", padx=(0, 6))
                    ok_btn = tk.Button(
                        btn_row, text="Connect", command=lambda: _finish(True),
                        bg="#0ea5e9", fg="#ffffff", activebackground="#0284c7", activeforeground="#ffffff",
                        relief="flat", bd=0, font=("Segoe UI", 10, "bold"), pady=8, cursor="hand2"
                    )
                    ok_btn.pack(side="left", expand=True, fill="x", padx=(6, 0))
                    win.after(45000, lambda: _finish(False))

                elif kind == "otp":
                    _, req_id, dev, code, on_dismiss = item
                    win, inner = _make_card(360, 198, GREEN, req_id)
                    done = [False]

                    def _dismiss(w=win, k=req_id, cb=on_dismiss, flag=done):
                        if flag[0]:
                            return
                        flag[0] = True
                        _destroy(w, k)
                        try:
                            cb()
                        except Exception:
                            pass

                    tk.Label(inner, text="●  SYNCORA  •  PAIRING CODE", fg=GREEN, bg=BG, font=("Segoe UI", 8, "bold"), anchor="w").pack(fill="x", padx=18, pady=(14, 2))
                    tk.Label(inner, text=f"Enter this code on {dev}", fg=MUTED, bg=BG, font=("Segoe UI", 9), anchor="w").pack(fill="x", padx=18, pady=(0, 10))
                    code_box = tk.Frame(inner, bg=SURFACE, highlightbackground=BORDER, highlightthickness=1)
                    code_box.pack(fill="x", padx=18, pady=(0, 14))
                    spaced = " ".join(list(str(code)))
                    tk.Label(code_box, text=spaced, fg=CYAN, bg=SURFACE, font=("Consolas", 24, "bold"), pady=10).pack()
                    dis_btn = tk.Button(
                        inner, text="Dismiss & Cancel", command=_dismiss,
                        bg="#2a1922", fg=RED, activebackground="#3b1f2d", activeforeground=RED,
                        relief="flat", bd=0, font=("Segoe UI", 9, "bold"), pady=7, cursor="hand2"
                    )
                    dis_btn.pack(fill="x", padx=18)
                    win.after(90000, _dismiss)

            root.after(120, _poll)

        root.after(100, _poll)
        root.mainloop()
