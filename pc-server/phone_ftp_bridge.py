"""
Syncora v1.0.0 — Pure-Python Local FTP Bridge for Windows File Explorer
Exposes the connected Android phone's storage at ftp://127.0.0.1:2121/
with full Browse, Copy/Paste, Drag-Drop Upload, Download, Mkdir, Rename & Delete.
Also creates a Windows "This PC -> Network Locations" shortcut with the Phone icon!
Zero pip packages & zero administrator privileges required.
"""

import json
import os
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
from pathlib import Path


def register_explorer_shortcut(phone_name: str, port: int = 2121) -> str:
    """Create a native Windows File Explorer Network Location shortcut with a Phone icon."""
    if sys.platform != "win32":
        return ""
    safe_name = "".join(c if c.isalnum() or c in " _-()" else "_" for c in (phone_name or "Syncora Phone")).strip()
    if not safe_name:
        safe_name = "Syncora Phone"
    appdata = os.environ.get("APPDATA", "")
    if not appdata:
        return ""
    net_dir = Path(appdata) / "Microsoft" / "Windows" / "Network Shortcuts" / safe_name
    try:
        net_dir.mkdir(parents=True, exist_ok=True)
        # desktop.ini sets the Phone icon in This PC -> Network Locations
        desktop_ini = net_dir / "desktop.ini"
        ini_text = (
            "[.ShellClassInfo]\r\n"
            "CLSID2={0AFACED1-E828-11D1-9187-B532F1E9575D}\r\n"
            "Flags=2\r\n"
            "IconResource=%SystemRoot%\\System32\\imageres.dll,-21\r\n"
            f"InfoTip=Syncora Wireless Phone Storage ({safe_name})\r\n"
        )
        desktop_ini.write_text(ini_text, encoding="utf-8")
        # Create target.lnk via hidden PowerShell WScript.Shell
        lnk_path = str(net_dir / "target.lnk").replace("'", "''")
        ps = (
            "$ws = New-Object -ComObject WScript.Shell;"
            f"$s = $ws.CreateShortcut('{lnk_path}');"
            f"$s.TargetPath = 'ftp://127.0.0.1:{port}/';"
            "$s.IconLocation = '%SystemRoot%\\System32\\imageres.dll,-21';"
            "$s.Save()"
        )
        subprocess.Popen(["powershell", "-WindowStyle", "Hidden", "-NoProfile", "-Command", ps], creationflags=0x08000000)
        # Mark folder read-only so Windows reads desktop.ini
        subprocess.Popen(["attrib", "+r", str(net_dir)], creationflags=0x08000000)
        subprocess.Popen(["attrib", "+h", "+s", str(desktop_ini)], creationflags=0x08000000)
        return str(net_dir)
    except Exception:
        return ""


def open_in_file_explorer(phone_name: str, port: int = 2121) -> bool:
    """Register shortcut and open Windows File Explorer directly to the Phone's storage."""
    if sys.platform != "win32":
        return False
    register_explorer_shortcut(phone_name, port)
    try:
        subprocess.Popen(["explorer.exe", f"ftp://127.0.0.1:{port}/"])
        return True
    except Exception:
        return False


class PhoneFTPBridge:
    """Lightweight RFC 959 passive FTP server proxying Syncora's PhoneFileServer."""

    def __init__(self, port: int = 2121):
        self.port = port
        self.phone_url: str = ""
        self.phone_token: str = ""
        self.phone_name: str = "Syncora Phone"
        self.phone_root: str = "/storage/emulated/0"
        self._sock: socket.socket | None = None
        self._running = False

    def set_target(self, phone_url: str, token: str, name: str = "Syncora Phone"):
        self.phone_url = (phone_url or "").rstrip("/")
        self.phone_token = token or ""
        self.phone_name = name or "Syncora Phone"
        if self.phone_url:
            threading.Thread(target=register_explorer_shortcut, args=(self.phone_name, self.port), daemon=True).start()

    def clear_target(self):
        self.phone_url = ""
        self.phone_token = ""

    def start(self):
        if self._running:
            return
        self._running = True
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.bind(("127.0.0.1", self.port))
            s.listen(16)
            self._sock = s
            threading.Thread(target=self._accept_loop, name="SyncoraFTPBridge", daemon=True).start()
        except Exception:
            self._running = False

    def stop(self):
        self._running = False
        try:
            if self._sock:
                self._sock.close()
        except Exception:
            pass

    def _accept_loop(self):
        while self._running and self._sock:
            try:
                conn, _ = self._sock.accept()
                conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                threading.Thread(target=self._handle_client, args=(conn,), daemon=True).start()
            except Exception:
                break

    def _virt_to_android(self, cwd: str, arg: str = "") -> str:
        if arg:
            if arg.startswith("/"):
                virt = arg
            else:
                virt = (cwd.rstrip("/") + "/" + arg)
        else:
            virt = cwd
        parts = []
        for p in virt.replace("\\", "/").split("/"):
            if not p or p == ".":
                continue
            if p == "..":
                if parts:
                    parts.pop()
            else:
                parts.append(p)
        if not parts:
            return self.phone_root
        return self.phone_root.rstrip("/") + "/" + "/".join(parts)

    def _norm_virt(self, cwd: str, arg: str = "") -> str:
        raw = arg if arg.startswith("/") else (cwd.rstrip("/") + "/" + arg)
        parts = []
        for p in raw.replace("\\", "/").split("/"):
            if not p or p == ".":
                continue
            if p == "..":
                if parts:
                    parts.pop()
            else:
                parts.append(p)
        return "/" + "/".join(parts)

    def _api_json(self, endpoint: str, params: dict, method: str = "GET", timeout: float = 10.0) -> dict | None:
        if not self.phone_url:
            return None
        params = dict(params)
        params["token"] = self.phone_token
        q = urllib.parse.urlencode(params)
        req = urllib.request.Request(f"{self.phone_url}{endpoint}?{q}", method=method)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return json.loads(r.read().decode("utf-8", errors="replace"))
        except Exception:
            return None

    def _handle_client(self, ctrl: socket.socket):
        cwd = "/"
        pasv_srv: socket.socket | None = None
        rename_from = ""

        def send(line: str):
            try:
                ctrl.sendall((line + "\r\n").encode("utf-8"))
            except Exception:
                pass

        def close_pasv():
            nonlocal pasv_srv
            if pasv_srv:
                try:
                    pasv_srv.close()
                except Exception:
                    pass
                pasv_srv = None

        send("220 Syncora Phone Storage FTP Bridge Ready")
        buf = b""
        try:
            ctrl.settimeout(120)
            while self._running:
                while b"\n" not in buf:
                    chunk = ctrl.recv(4096)
                    if not chunk:
                        return
                    buf += chunk
                raw_line, buf = buf.split(b"\n", 1)
                line = raw_line.decode("utf-8", errors="replace").strip("\r\n ")
                if not line:
                    continue
                sp = line.find(" ")
                cmd = (line if sp < 0 else line[:sp]).upper()
                arg = "" if sp < 0 else line[sp + 1:].strip()

                if cmd == "USER":
                    send("331 OK, password optional")
                elif cmd == "PASS":
                    send("230 Logged in to Syncora Phone")
                elif cmd == "SYST":
                    send("215 UNIX Type: L8")
                elif cmd == "FEAT":
                    send("211-Features:\r\n UTF8\r\n SIZE\r\n PASV\r\n211 End")
                elif cmd == "OPTS":
                    send("200 OK")
                elif cmd == "TYPE":
                    send("200 Type set")
                elif cmd == "NOOP":
                    send("200 OK")
                elif cmd == "PWD" or cmd == "XPWD":
                    send(f'257 "{cwd}" is current directory')
                elif cmd == "CWD":
                    new_v = self._norm_virt(cwd, arg)
                    if not self.phone_url:
                        cwd = new_v
                        send("250 OK")
                    else:
                        d = self._api_json("/api/list", {"path": "" if new_v == "/" else self._virt_to_android(new_v)})
                        if d and "items" in d:
                            if new_v == "/" and d.get("path"):
                                self.phone_root = d["path"]
                            cwd = new_v
                            send("250 Directory changed")
                        else:
                            send("550 Directory not found")
                elif cmd == "CDUP":
                    cwd = self._norm_virt(cwd, "..")
                    send("250 OK")
                elif cmd == "PASV":
                    close_pasv()
                    pasv_srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                    pasv_srv.bind(("127.0.0.1", 0))
                    pasv_srv.listen(1)
                    pasv_srv.settimeout(15)
                    p = pasv_srv.getsockname()[1]
                    send(f"227 Entering Passive Mode (127,0,0,1,{p >> 8},{p & 255}).")
                elif cmd in ("LIST", "NLST"):
                    if not pasv_srv:
                        send("425 Use PASV first"); continue
                    target_arg = "" if arg.startswith("-") else arg
                    a_path = "" if (cwd == "/" and not target_arg) else self._virt_to_android(cwd, target_arg)
                    d = self._api_json("/api/list", {"path": a_path})
                    if d and a_path == "" and d.get("path"):
                        self.phone_root = d["path"]
                    send("150 Opening data connection")
                    try:
                        data_conn, _ = pasv_srv.accept()
                        with data_conn:
                            lines = []
                            for it in (d or {}).get("items", []):
                                nm = it["name"]
                                if cmd == "NLST":
                                    lines.append(nm)
                                else:
                                    is_d = it.get("is_dir", False)
                                    perm = "drwxr-xr-x" if is_d else "-rw-r--r--"
                                    sz = 0 if is_d else int(it.get("size", 0))
                                    mt = it.get("mtime") or int(time.time())
                                    dt_str = time.strftime("%b %d %H:%M", time.localtime(mt))
                                    lines.append(f"{perm} 1 phone phone {sz:12d} {dt_str} {nm}")
                            payload = ("\r\n".join(lines) + ("\r\n" if lines else "")).encode("utf-8")
                            data_conn.sendall(payload)
                        send("226 Transfer complete")
                    except Exception:
                        send("426 Connection error")
                    finally:
                        close_pasv()
                elif cmd == "SIZE":
                    a_path = self._virt_to_android(cwd, arg)
                    parent = os.path.dirname(a_path)
                    base = os.path.basename(a_path)
                    d = self._api_json("/api/list", {"path": parent})
                    sz = None
                    for it in (d or {}).get("items", []):
                        if it["name"] == base and not it.get("is_dir"):
                            sz = int(it.get("size", 0)); break
                    send(f"213 {sz}" if sz is not None else "550 File not found")
                elif cmd == "RETR":
                    if not pasv_srv or not self.phone_url:
                        send("425 Use PASV first"); continue
                    a_path = self._virt_to_android(cwd, arg)
                    q = urllib.parse.urlencode({"path": a_path, "token": self.phone_token})
                    send("150 Downloading from phone")
                    try:
                        data_conn, _ = pasv_srv.accept()
                        with data_conn, urllib.request.urlopen(f"{self.phone_url}/api/download?{q}", timeout=60) as r:
                            while True:
                                chunk = r.read(262144)
                                if not chunk:
                                    break
                                data_conn.sendall(chunk)
                        send("226 Transfer complete")
                    except Exception:
                        send("550 Failed to read file")
                    finally:
                        close_pasv()
                elif cmd == "STOR":
                    if not pasv_srv or not self.phone_url:
                        send("425 Use PASV first"); continue
                    a_path = self._virt_to_android(cwd, arg)
                    parent_dir = os.path.dirname(a_path)
                    fname = os.path.basename(a_path)
                    send("150 Uploading to phone")
                    try:
                        data_conn, _ = pasv_srv.accept()
                        chunks = []
                        with data_conn:
                            while True:
                                c = data_conn.recv(262144)
                                if not c:
                                    break
                                chunks.append(c)
                        body = b"".join(chunks)
                        q = urllib.parse.urlencode({"path": parent_dir, "filename": fname, "token": self.phone_token})
                        req = urllib.request.Request(
                            f"{self.phone_url}/api/upload?{q}", data=body, method="POST",
                            headers={"Content-Length": str(len(body))}
                        )
                        with urllib.request.urlopen(req, timeout=120) as r:
                            r.read()
                        send("226 Upload complete")
                    except Exception:
                        send("550 Upload failed")
                    finally:
                        close_pasv()
                elif cmd in ("MKD", "XMKD"):
                    a_path = self._virt_to_android(cwd, arg)
                    res = self._api_json("/api/mkdir", {"path": os.path.dirname(a_path), "name": os.path.basename(a_path)}, method="POST")
                    send(f'257 "{arg}" created' if (res and res.get("ok")) else "550 Mkdir failed")
                elif cmd in ("DELE", "RMD", "XRMD"):
                    a_path = self._virt_to_android(cwd, arg)
                    res = self._api_json("/api/delete", {"path": a_path}, method="POST")
                    send("250 Deleted" if (res and res.get("ok")) else "550 Delete failed")
                elif cmd == "RNFR":
                    rename_from = self._virt_to_android(cwd, arg)
                    send("350 Ready for RNTO")
                elif cmd == "RNTO":
                    new_name = os.path.basename(arg.replace("\\", "/"))
                    res = self._api_json("/api/rename", {"path": rename_from, "new_name": new_name}, method="POST")
                    rename_from = ""
                    send("250 Renamed" if (res and res.get("ok")) else "550 Rename failed")
                elif cmd == "QUIT":
                    send("221 Bye")
                    return
                else:
                    send("502 Command not implemented")
        except Exception:
            pass
        finally:
            close_pasv()
            try:
                ctrl.close()
            except Exception:
                pass
