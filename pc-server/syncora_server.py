"""
Syncora v1.0.0 — Complete All-in-One Phone <-> PC Companion Server
Zero mandatory dependencies!

Features:
  - UDP LAN Auto-Discovery Responder (Port 8767) so Android App finds PC by Name
  - 3 Pairing Flows:
      1) Manual IP -> PC Connect/Cancel approval popup
      2) Auto-Scan -> PC 6-digit OTP code (Telegram-style 6-box verification)
      3) QR Scan   -> PC Connect/Cancel approval popup
  - Unified Mouse + 104-Key Keyboard + Lossless Large Paste + Two-Way Clipboard
  - Full PC File Explorer (Drives, Rename, Delete, Move, Mkdir, Upload, Download,
    Live Text/Code Preview, HTTP 206 Range Video/Audio/Gallery Streaming)
  - Live Multi-Monitor PC Screen & Touch-Screen + Virtual Webcam/Mic + Phone Mirror
"""

import argparse
import asyncio
import base64
import hashlib
import json
import mimetypes
import secrets
import socket
import struct
import sys
import threading
import time
import traceback
import urllib.parse
import webbrowser
from pathlib import Path

from av_bridge import SyncoraAVBridge
from file_manager import SyncoraFileManager
from qr_svg import make_qr_svg
from screen_stream import HAS_PIL, capture_screen_jpeg, list_monitors
from phone_ftp_bridge import PhoneFTPBridge, open_in_file_explorer
from win_input import SyncoraInputEngine
from win_popup import SyncoraWinNotifier

WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
DISCOVERY_PORT = 8767
SERVER_DIR = Path(__file__).resolve().parent
REPO_ROOT = SERVER_DIR.parent


def _find_dir(candidates, required_file=None):
    for c in candidates:
        if c.is_dir() and (required_file is None or (c / required_file).is_file()):
            return c
    return candidates[0]


WEB_DIR = _find_dir([REPO_ROOT / "web-client", SERVER_DIR / "web-client", SERVER_DIR / "web", REPO_ROOT], "dashboard.html")
ASSETS_DIR = _find_dir([REPO_ROOT / "assets", SERVER_DIR / "assets", WEB_DIR / "assets"])


def get_lan_ip() -> str:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        if ip and not ip.startswith("127."):
            return ip
    except Exception:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127.") and not ip.startswith("169.254."):
                return ip
    except Exception:
        pass
    return "127.0.0.1"


class DiscoveryProtocol(asyncio.DatagramProtocol):
    """Responds to Android LAN Auto-Scan UDP broadcasts on port 8767."""

    def __init__(self, server_ref):
        self.srv = server_ref
        self.transport = None

    def connection_made(self, transport):
        self.transport = transport

    def datagram_received(self, data, addr):
        try:
            msg = data.decode("utf-8", errors="ignore").strip()
            if msg.startswith("SYNCORA_DISCOVER"):
                reply = json.dumps({
                    "app": "Syncora",
                    "name": self.srv.pc_name,
                    "ip": self.srv.lan_ip,
                    "port": self.srv.port,
                    "version": "1.0.0",
                }).encode("utf-8")
                self.transport.sendto(reply, addr)
        except Exception:
            pass


class WebSocketClient:
    def __init__(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter, client_id: str, role: str, ip: str):
        self.reader = reader
        self.writer = writer
        self.client_id = client_id
        self.role = role
        self.ip = ip
        self.device_name = "Phone" if role == "phone" else "PC Dashboard"
        self.phone_server_url = ""
        self.phone_server_token = ""
        self.connected_at = time.time()
        self.closed = False
        self._write_lock = asyncio.Lock()

    async def send_text(self, message: str):
        if self.closed:
            return
        payload = message.encode("utf-8")
        header = bytearray([0x81])
        length = len(payload)
        if length < 126:
            header.append(length)
        elif length < 65536:
            header.append(126)
            header.extend(struct.pack("!H", length))
        else:
            header.append(127)
            header.extend(struct.pack("!Q", length))
        async with self._write_lock:
            try:
                self.writer.write(bytes(header) + payload)
                await self.writer.drain()
            except Exception:
                self.closed = True

    async def send_binary(self, payload: bytes):
        if self.closed or not payload:
            return
        header = bytearray([0x82])
        length = len(payload)
        if length < 126:
            header.append(length)
        elif length < 65536:
            header.append(126)
            header.extend(struct.pack("!H", length))
        else:
            header.append(127)
            header.extend(struct.pack("!Q", length))
        async with self._write_lock:
            try:
                self.writer.write(bytes(header) + payload)
                await self.writer.drain()
            except Exception:
                self.closed = True

    async def send_json(self, obj: dict):
        await self.send_text(json.dumps(obj, ensure_ascii=False))

    async def send_pong(self, payload: bytes):
        if self.closed:
            return
        header = bytearray([0x8A, len(payload)])
        async with self._write_lock:
            try:
                self.writer.write(bytes(header) + payload)
                await self.writer.drain()
            except Exception:
                self.closed = True

    async def recv_message(self):
        fragments = bytearray()
        while True:
            try:
                hdr = await self.reader.readexactly(2)
            except (asyncio.IncompleteReadError, ConnectionError, OSError):
                self.closed = True
                return None
            b1, b2 = hdr[0], hdr[1]
            fin = (b1 & 0x80) != 0
            opcode = b1 & 0x0F
            masked = (b2 & 0x80) != 0
            length = b2 & 0x7F
            if length == 126:
                length = struct.unpack("!H", await self.reader.readexactly(2))[0]
            elif length == 127:
                length = struct.unpack("!Q", await self.reader.readexactly(8))[0]
            if length > 4 * 1024 * 1024:
                self.closed = True
                return None
            mask_key = await self.reader.readexactly(4) if masked else None
            payload = await self.reader.readexactly(length) if length > 0 else b""
            if masked and mask_key:
                payload = bytes(b ^ mask_key[i & 3] for i, b in enumerate(payload))
            if opcode == 0x8:
                self.closed = True
                return None
            if opcode == 0x9:
                await self.send_pong(payload[:125])
                continue
            if opcode == 0xA:
                continue
            if opcode in (0x1, 0x0):
                fragments.extend(payload)
                if fin:
                    return fragments.decode("utf-8", errors="replace")


class SyncoraServer:
    def __init__(self, host: str = "0.0.0.0", port: int = 8765):
        self.host = host
        self.port = port
        self.lan_ip = get_lan_ip()
        self.hostname = socket.gethostname()
        self.pc_name = self.hostname
        self.monitor_position = "right"  # left | right | top | bottom
        self.token = secrets.token_urlsafe(16)
        self.pin = f"{secrets.randbelow(900000) + 100000}"
        self.engine = SyncoraInputEngine()
        self.files = SyncoraFileManager(REPO_ROOT)
        self.av = SyncoraAVBridge()
        self.notifier = SyncoraWinNotifier()
        self.ftp_bridge = PhoneFTPBridge(port=2121)

        # Pairing requests: req_id -> {method, device_name, ip, status, otp, created}
        self.pair_requests: dict[str, dict] = {}
        self.audio_subscribers: set[WebSocketClient] = set()
        self._audio_thread = None
        self._audio_stop = threading.Event()
        self._last_mic_level: int = 0

        # Phone Mirror state
        self.phone_mirror_jpeg: bytes = b""
        self.phone_mirror_ts: float = 0.0
        self._mirror_event = asyncio.Event()

        self.clients: dict[str, WebSocketClient] = {}
        self.clipboard_history: list[dict] = []
        self.last_clipboard: str = self.engine.get_clipboard()
        self.activity_log: list[dict] = []
        self._server = None
        self._clip_task = None
        self._udp_transport = None

    @property
    def pair_url(self) -> str:
        # QR encodes URL with qr=1 so phone triggers Connect/Cancel approval on PC
        return f"http://{self.lan_ip}:{self.port}/?qr=1"

    @property
    def base_url(self) -> str:
        return f"http://{self.lan_ip}:{self.port}/"

    def log_event(self, text: str, kind: str = "info"):
        entry = {"ts": time.strftime("%H:%M:%S"), "text": text, "kind": kind}
        self.activity_log.insert(0, entry)
        self.activity_log = self.activity_log[:30]
        asyncio.create_task(self.broadcast_dashboards({"type": "activity", "entry": entry}))

    async def broadcast_dashboards(self, msg: dict):
        dead = []
        for cid, c in list(self.clients.items()):
            if c.role == "dashboard":
                await c.send_json(msg)
                if c.closed:
                    dead.append(cid)
        for cid in dead:
            self.clients.pop(cid, None)

    async def broadcast_phones(self, msg: dict):
        dead = []
        for cid, c in list(self.clients.items()):
            if c.role == "phone":
                await c.send_json(msg)
                if c.closed:
                    dead.append(cid)
        for cid in dead:
            self.clients.pop(cid, None)

    def get_connected_phones(self) -> list[dict]:
        return [
            {
                "id": c.client_id, "name": c.device_name, "ip": c.ip,
                "phone_server_url": c.phone_server_url, "phone_server_token": c.phone_server_token,
                "connected_at": time.strftime("%H:%M:%S", time.localtime(c.connected_at)),
            }
            for c in self.clients.values() if c.role == "phone" and not c.closed
        ]

    async def notify_device_list(self):
        await self.broadcast_dashboards({"type": "devices", "phones": self.get_connected_phones()})

    def record_clipboard(self, text: str, source: str):
        if not text:
            return
        entry = {"text": text, "source": source, "ts": time.strftime("%H:%M:%S")}
        if self.clipboard_history and self.clipboard_history[0]["text"] == text:
            return
        self.clipboard_history.insert(0, entry)
        self.clipboard_history = self.clipboard_history[:15]

    async def clipboard_watcher(self):
        while True:
            try:
                current = self.engine.get_clipboard()
                if current and current != self.last_clipboard:
                    self.last_clipboard = current
                    self.record_clipboard(current, "pc")
                    await self.broadcast_phones({"type": "clipboard_update", "text": current, "source": "pc", "history": self.clipboard_history})
                    self.log_event(f"PC Clipboard synced ({len(current)} chars)", "clipboard")
            except Exception:
                pass
            await asyncio.sleep(0.45)

    def _is_local(self, peer_ip: str) -> bool:
        return peer_ip in ("127.0.0.1", "::1", "localhost")

    def _is_authorized(self, query: dict, peer_ip: str, allow_local: bool = False) -> bool:
        if allow_local and self._is_local(peer_ip):
            return True
        tok = (query.get("token") or [""])[0]
        pin = (query.get("pin") or [""])[0]
        return secrets.compare_digest(tok, self.token) or secrets.compare_digest(pin, self.pin)

    async def _safe_close(self, writer):
        try:
            await writer.drain()
        except Exception:
            pass
        try:
            if writer.can_write_eof():
                writer.write_eof()
        except Exception:
            pass
        try:
            writer.close()
            await asyncio.wait_for(writer.wait_closed(), timeout=1.0)
        except Exception:
            pass

    async def _send_http(self, writer, status: str, content_type: str, body: bytes, extra_headers=None):
        headers = [
            f"HTTP/1.1 {status}", f"Content-Type: {content_type}",
            f"Content-Length: {len(body)}", "Cache-Control: no-store",
            "Access-Control-Allow-Origin: *",
            "Access-Control-Allow-Methods: GET, POST, OPTIONS",
            "Access-Control-Allow-Headers: Content-Type, X-Filename",
            "Connection: close",
        ]
        if extra_headers:
            headers.extend(extra_headers)
        writer.write(("\r\n".join(headers) + "\r\n\r\n").encode("utf-8") + body)
        await writer.drain()

    async def _send_json(self, writer, obj: dict, status: str = "200 OK"):
        await self._send_http(writer, status, "application/json; charset=utf-8", json.dumps(obj, ensure_ascii=False).encode("utf-8"))

    async def _stream_file_response(self, writer, file_path: Path, range_header: str = "", as_download: bool = False):
        if not file_path.exists() or not file_path.is_file():
            await self._send_http(writer, "404 Not Found", "text/plain", b"File not found")
            return
        file_size = file_path.stat().st_size
        mime = self.files.guess_mime(file_path)
        start, end, is_partial = self.files.parse_range_header(range_header, file_size)
        if start is None:
            await self._send_http(writer, "416 Range Not Satisfiable", "text/plain", b"Invalid Range", extra_headers=[f"Content-Range: bytes */{file_size}"])
            return
        chunk_len = (end - start + 1) if file_size > 0 else 0
        status = "206 Partial Content" if is_partial else "200 OK"
        headers = [f"HTTP/1.1 {status}", f"Content-Type: {mime}", f"Content-Length: {chunk_len}", "Accept-Ranges: bytes", "Access-Control-Allow-Origin: *", "Connection: close"]
        if is_partial:
            headers.append(f"Content-Range: bytes {start}-{end}/{file_size}")
        if as_download:
            headers.append(f"Content-Disposition: attachment; filename*=UTF-8''{urllib.parse.quote(file_path.name)}")
        writer.write(("\r\n".join(headers) + "\r\n\r\n").encode("utf-8"))
        await writer.drain()
        if chunk_len == 0:
            return
        remaining = chunk_len
        with open(file_path, "rb") as f:
            f.seek(start)
            while remaining > 0:
                buf = f.read(min(65536, remaining))
                if not buf:
                    break
                writer.write(buf)
                await writer.drain()
                remaining -= len(buf)

    async def _stream_pc_screen_mjpeg(self, writer, fps: int = 12, quality: int = 60, max_width: int = 1280, monitor: int = 0):
        fps = max(2, min(25, fps))
        delay = 1.0 / fps
        boundary = b"syncoraframe"
        writer.write(b"HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=syncoraframe\r\nCache-Control: no-store, no-cache\r\nConnection: close\r\n\r\n")
        await writer.drain()
        try:
            while True:
                t0 = time.monotonic()
                frame = await asyncio.to_thread(capture_screen_jpeg, max_width, quality, monitor)
                if not frame:
                    break
                writer.write(b"--" + boundary + b"\r\nContent-Type: image/jpeg\r\n" + f"Content-Length: {len(frame)}\r\n\r\n".encode("utf-8") + frame + b"\r\n")
                await writer.drain()
                elapsed = time.monotonic() - t0
                if elapsed < delay:
                    await asyncio.sleep(delay - elapsed)
        except (ConnectionError, OSError, asyncio.CancelledError):
            pass

    async def _stream_event_mjpeg(self, writer, boundary_str: str, get_frame, wait_event):
        boundary = boundary_str.encode("utf-8")
        writer.write(f"HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary={boundary_str}\r\nCache-Control: no-store, no-cache\r\nConnection: close\r\n\r\n".encode("utf-8"))
        await writer.drain()
        try:
            while True:
                frame = get_frame()
                if not frame:
                    await wait_event()
                    frame = get_frame()
                if frame:
                    writer.write(b"--" + boundary + b"\r\nContent-Type: image/jpeg\r\n" + f"Content-Length: {len(frame)}\r\n\r\n".encode("utf-8") + frame + b"\r\n")
                    await writer.drain()
                await wait_event()
        except (ConnectionError, OSError, asyncio.CancelledError):
            pass

    async def _receive_stream_upload(self, reader: asyncio.StreamReader, content_length: int, dest: Path) -> int:
        written = 0
        with open(dest, "wb", buffering=2097152) as f:
            while written < content_length:
                chunk = await reader.read(min(1048576, content_length - written))
                if not chunk:
                    break
                f.write(chunk)
                written += len(chunk)
        return written

    async def handle_connection(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter):
        try:
            raw_sock = writer.get_extra_info("socket")
            if raw_sock is not None:
                raw_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except Exception:
            pass
        peer = writer.get_extra_info("peername")
        peer_ip = peer[0] if peer else "unknown"
        try:
            request_line = await asyncio.wait_for(reader.readline(), timeout=10.0)
            if not request_line:
                await self._safe_close(writer)
                return
            parts = request_line.decode("utf-8", errors="replace").strip().split(" ")
            if len(parts) < 2:
                await self._safe_close(writer)
                return
            method, target = parts[0].upper(), parts[1]

            headers = {}
            while True:
                line = await asyncio.wait_for(reader.readline(), timeout=5.0)
                if not line or line in (b"\r\n", b"\n"):
                    break
                if b":" in line:
                    k, v = line.decode("utf-8", errors="replace").split(":", 1)
                    headers[k.strip().lower()] = v.strip()

            if method == "OPTIONS":
                await self._send_http(writer, "204 No Content", "text/plain", b"")
                await self._safe_close(writer)
                return

            content_length = int(headers.get("content-length", "0") or "0")
            parsed = urllib.parse.urlsplit(target)
            path = parsed.path
            query = urllib.parse.parse_qs(parsed.query)

            # WebSocket Upgrade
            if headers.get("upgrade", "").lower() == "websocket" and path == "/ws":
                role = (query.get("role") or ["phone"])[0]
                if not self._is_authorized(query, peer_ip, allow_local=(role == "dashboard")):
                    await self._send_http(writer, "401 Unauthorized", "text/plain", b"Invalid PIN or Token")
                    await self._safe_close(writer)
                    return
                ws_key = headers.get("sec-websocket-key", "")
                accept = base64.b64encode(hashlib.sha1((ws_key + WS_MAGIC).encode()).digest()).decode()
                writer.write(f"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: {accept}\r\n\r\n".encode("utf-8"))
                await writer.drain()
                await self.handle_ws(reader, writer, role, peer_ip)
                return

            # ---------------- API: Pairing Flows (IP / QR / Auto-Scan OTP) ----------------
            if path == "/api/pair/request" and method == "POST":
                body = await reader.readexactly(content_length) if content_length > 0 else b"{}"
                data = json.loads(body.decode("utf-8") or "{}")
                pmethod = str(data.get("method", "ip")).lower()  # "ip" | "qr" | "scan"
                dev_name = str(data.get("device_name", "Android Phone"))[:50]
                req_id = secrets.token_hex(8)
                otp = f"{secrets.randbelow(900000) + 100000}" if pmethod == "scan" else ""
                rec = {
                    "req_id": req_id, "method": pmethod, "device_name": dev_name,
                    "ip": peer_ip, "status": "otp_pending" if pmethod == "scan" else "pending",
                    "otp": otp, "created": time.time(),
                }
                self.pair_requests[req_id] = rec
                try:
                    if pmethod == "scan":
                        self.log_event(f"OTP sent for {dev_name}: {otp}", "connect")
                        print(f"[Syncora OTP] Enter {otp} on {dev_name}")
                        def _on_otp_dismiss(rid=req_id):
                            r = self.pair_requests.get(rid)
                            if r and r.get("status") == "otp_pending":
                                r["status"] = "rejected"
                        self.notifier.show_otp_code(req_id, dev_name, otp, _on_otp_dismiss)
                    else:
                        self.log_event(f"Connect request ({pmethod.upper()}) from {dev_name}", "connect")
                        def _on_pair_res(approved: bool, rid=req_id):
                            r = self.pair_requests.get(rid)
                            if r and r.get("status") == "pending":
                                r["status"] = "approved" if approved else "rejected"
                        self.notifier.show_pair_request(req_id, dev_name, peer_ip, pmethod, _on_pair_res)
                except Exception as notify_exc:
                    print(f"[Syncora Pair Notify Warning] {notify_exc}")
                await self._send_json(writer, {"req_id": req_id, "status": rec["status"], "pc_name": self.pc_name})
                await self._safe_close(writer)
                return

            if path == "/api/pair/status":
                req_id = (query.get("req_id") or [""])[0]
                rec = self.pair_requests.get(req_id)
                if not rec:
                    await self._send_json(writer, {"status": "not_found"}, "404 Not Found")
                else:
                    resp = {"status": rec["status"], "pc_name": self.pc_name}
                    if rec["status"] == "approved":
                        resp["token"] = self.token
                    await self._send_json(writer, resp)
                await self._safe_close(writer)
                return

            if path == "/api/pair/respond" and method == "POST":
                if not self._is_local(peer_ip):
                    await self._send_json(writer, {"error": "Local PC Dashboard only"}, "403 Forbidden")
                    await self._safe_close(writer)
                    return
                body = await reader.readexactly(content_length) if content_length > 0 else b"{}"
                data = json.loads(body.decode("utf-8") or "{}")
                req_id = str(data.get("req_id", ""))
                approve = bool(data.get("approve", False))
                rec = self.pair_requests.get(req_id)
                if rec:
                    rec["status"] = "approved" if approve else "rejected"
                    self.notifier.close_popup(req_id)
                    self.log_event(f"Connection {'approved' if approve else 'cancelled'} for {rec['device_name']}", "connect")
                await self._send_json(writer, {"ok": True, "status": rec["status"] if rec else "not_found"})
                await self._safe_close(writer)
                return

            if path == "/api/pair/verify-otp" and method == "POST":
                body = await reader.readexactly(content_length) if content_length > 0 else b"{}"
                data = json.loads(body.decode("utf-8") or "{}")
                req_id = str(data.get("req_id", ""))
                code = str(data.get("code", "")).strip()
                rec = self.pair_requests.get(req_id)
                if rec and rec["method"] == "scan" and secrets.compare_digest(code, rec["otp"]):
                    rec["status"] = "approved"
                    self.notifier.close_popup(req_id)
                    await self._send_json(writer, {"ok": True, "token": self.token, "pc_name": self.pc_name})
                else:
                    await self._send_json(writer, {"ok": False, "error": "Invalid code"}, "401 Unauthorized")
                await self._safe_close(writer)
                return

            # ---------------- API: Info & Auth ----------------
            if path == "/api/info":
                is_local = self._is_local(peer_ip)
                info = {
                    "app": "Syncora", "phase": "v1.0.0 — Complete All-in-One Suite", "version": "1.0.0",
                    "hostname": self.hostname, "pc_name": self.pc_name,
                    "monitor_position": self.monitor_position,
                    "lan_ip": self.lan_ip, "port": self.port, "base_url": self.base_url,
                    "screen_stream_ready": HAS_PIL, "monitors": list_monitors(),
                    "av_status": self.av.get_status(),
                    "phone_mirror_live": (time.time() - self.phone_mirror_ts < 4.0) and bool(self.phone_mirror_jpeg),
                    "phones": self.get_connected_phones(), "activity": self.activity_log,
                    "file_settings": self.files.get_settings(),
                }
                if is_local:
                    info["pin"] = self.pin
                    info["token"] = self.token
                    info["pair_url"] = self.pair_url
                await self._send_json(writer, info)
                await self._safe_close(writer)
                return

            if path == "/api/verify":
                ok = self._is_authorized(query, peer_ip, allow_local=False)
                await self._send_json(writer, {"ok": ok, "token": self.token if ok else "", "hostname": self.pc_name}, status="200 OK" if ok else "401 Unauthorized")
                await self._safe_close(writer)
                return

            if path == "/api/qr.svg":
                await self._send_http(writer, "200 OK", "image/svg+xml; charset=utf-8", make_qr_svg(self.pair_url, fg="#0a0f1f", bg="#ffffff").encode("utf-8"))
                await self._safe_close(writer)
                return

            # ---------------- API: Settings ----------------
            if path == "/api/settings" and method == "POST":
                body = await reader.readexactly(content_length) if content_length > 0 else b"{}"
                data = json.loads(body.decode("utf-8") or "{}")
                # Phone can update monitor_position; only local PC Dashboard can toggle PC File Access or PC Name
                if "monitor_position" in data and data["monitor_position"] in ("left", "right", "top", "bottom"):
                    self.monitor_position = data["monitor_position"]
                if self._is_local(peer_ip):
                    if data.get("pc_name"):
                        self.pc_name = str(data["pc_name"]).strip()[:40]
                    updated = self.files.update_settings(enabled=data.get("pc_files_enabled"), scope=data.get("scope"), custom_root=data.get("custom_root"))
                    await self.broadcast_phones({"type": "file_settings_changed", "settings": updated})
                else:
                    updated = self.files.get_settings()
                updated["pc_name"] = self.pc_name
                updated["monitor_position"] = self.monitor_position
                await self._send_json(writer, updated)
                await self._safe_close(writer)
                return

            # ---------------- API: Full PC File Explorer (Rename, Delete, Move, Text Preview, Stream) ----------------
            if path == "/api/files/list":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_json(writer, {"error": "Unauthorized"}, "401 Unauthorized")
                    await self._safe_close(writer)
                    return
                try:
                    await self._send_json(writer, self.files.list_directory(
                        (query.get("path") or [""])[0],
                        show_hidden=((query.get("show_hidden") or ["0"])[0] == "1"),
                        sort_by=(query.get("sort_by") or ["name"])[0],
                        sort_order=(query.get("sort_order") or ["asc"])[0],
                    ))
                except (PermissionError, FileNotFoundError) as e:
                    await self._send_json(writer, {"enabled": self.files.enabled, "error": str(e), "items": []}, "403 Forbidden")
                await self._safe_close(writer)
                return

            if path == "/api/files/thumb":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_http(writer, "401 Unauthorized", "text/plain", b"Unauthorized")
                    await self._safe_close(writer)
                    return
                try:
                    thumb = await asyncio.to_thread(self.files.make_image_thumbnail, (query.get("path") or [""])[0])
                    if thumb:
                        await self._send_http(writer, "200 OK", "image/jpeg", thumb, extra_headers=["Cache-Control: max-age=300"])
                    else:
                        await self._send_http(writer, "404 Not Found", "text/plain", b"No thumbnail")
                except Exception:
                    await self._send_http(writer, "404 Not Found", "text/plain", b"No thumbnail")
                await self._safe_close(writer)
                return

            if path == "/api/files/tree":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_json(writer, {"error": "Unauthorized"}, "401 Unauthorized")
                    await self._safe_close(writer)
                    return
                try:
                    tree = await asyncio.to_thread(self.files.list_tree, (query.get("path") or [""])[0])
                    await self._send_json(writer, tree)
                except Exception as e:
                    await self._send_json(writer, {"ok": False, "error": str(e)}, "400 Bad Request")
                await self._safe_close(writer)
                return

            if path == "/api/phone/disconnect" and method == "POST":
                if not self._is_local(peer_ip):
                    await self._send_json(writer, {"error": "Local PC Dashboard only"}, "403 Forbidden")
                    await self._safe_close(writer)
                    return
                body = await reader.readexactly(content_length) if content_length > 0 else b"{}"
                data = json.loads(body.decode("utf-8") or "{}")
                cid_target = str(data.get("id", ""))
                kicked = 0
                for cid, c in list(self.clients.items()):
                    if c.role in ("phone", "screen") and (not cid_target or cid == cid_target):
                        try:
                            await c.send_json({"type": "force_disconnect", "reason": "Disconnected from PC"})
                        except Exception:
                            pass
                        c.closed = True
                        try:
                            c.writer.close()
                        except Exception:
                            pass
                        self.clients.pop(cid, None)
                        kicked += 1
                self.ftp_bridge.clear_target()
                await self.notify_device_list()
                await self._send_json(writer, {"ok": True, "disconnected": kicked})
                await self._safe_close(writer)
                return

            if path == "/api/phone/open-explorer" and method == "POST":
                if not self._is_local(peer_ip):
                    await self._send_json(writer, {"error": "Local PC Dashboard only"}, "403 Forbidden")
                    await self._safe_close(writer)
                    return
                phones = self.get_connected_phones()
                native_p = next((p for p in phones if p.get("phone_server_url")), None)
                if not native_p:
                    await self._send_json(writer, {"ok": False, "error": "No Android app connected"}, "400 Bad Request")
                else:
                    self.ftp_bridge.set_target(native_p["phone_server_url"], native_p.get("phone_server_token", ""), native_p["name"])
                    opened = open_in_file_explorer(native_p["name"], self.ftp_bridge.port)
                    await self._send_json(writer, {"ok": True, "opened": opened, "ftp_url": f"ftp://127.0.0.1:{self.ftp_bridge.port}/"})
                await self._safe_close(writer)
                return

            if path == "/api/files/text":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_json(writer, {"error": "Unauthorized"}, "401 Unauthorized")
                    await self._safe_close(writer)
                    return
                try:
                    await self._send_json(writer, self.files.read_text_preview((query.get("path") or [""])[0]))
                except Exception as e:
                    await self._send_json(writer, {"error": str(e)}, "400 Bad Request")
                await self._safe_close(writer)
                return

            if path in ("/api/files/stream", "/api/files/download"):
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_http(writer, "401 Unauthorized", "text/plain", b"Unauthorized")
                    await self._safe_close(writer)
                    return
                req_path = (query.get("path") or [""])[0]
                allow_received = self._is_local(peer_ip) or ((query.get("cast") or [""])[0] == "1")
                if not self.files.enabled and not allow_received:
                    await self._send_http(writer, "403 Forbidden", "text/plain", b"PC File Access is OFF")
                    await self._safe_close(writer)
                    return
                try:
                    fp = self.files.resolve_safe_path(req_path, allow_received=allow_received)
                    if path == "/api/files/download" and fp.is_dir():
                        zname, zbytes = await asyncio.to_thread(self.files.make_folder_zip_bytes, req_path)
                        hdrs = [f'Content-Disposition: attachment; filename="{zname}"']
                        await self._send_http(writer, "200 OK", "application/zip", zbytes, extra_headers=hdrs)
                    else:
                        await self._stream_file_response(writer, fp, range_header=headers.get("range", ""), as_download=(path == "/api/files/download"))
                except PermissionError as e:
                    await self._send_http(writer, "403 Forbidden", "text/plain", str(e).encode("utf-8"))
                await self._safe_close(writer)
                return

            if path in ("/api/files/mkdir", "/api/files/rename", "/api/files/delete", "/api/files/move", "/api/files/copy") and method == "POST":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_json(writer, {"error": "Unauthorized"}, "401 Unauthorized")
                    await self._safe_close(writer)
                    return
                body = await reader.readexactly(content_length) if content_length > 0 else b"{}"
                data = json.loads(body.decode("utf-8") or "{}")
                try:
                    if path == "/api/files/mkdir":
                        res_p = self.files.make_dir(data.get("path", ""), data.get("name", "New Folder"))
                        await self._send_json(writer, {"ok": True, "path": res_p})
                    elif path == "/api/files/rename":
                        res_p = self.files.rename_item(data.get("path", ""), data.get("new_name", ""))
                        await self._send_json(writer, {"ok": True, "path": res_p})
                    elif path == "/api/files/delete":
                        self.files.delete_item(data.get("path", ""))
                        await self._send_json(writer, {"ok": True})
                    elif path == "/api/files/move":
                        res_p = self.files.move_item(data.get("path", ""), data.get("dest_dir", ""))
                        await self._send_json(writer, {"ok": True, "path": res_p})
                    elif path == "/api/files/copy":
                        res_p = self.files.copy_item(data.get("path", ""), data.get("dest_dir", ""))
                        await self._send_json(writer, {"ok": True, "path": res_p})
                except Exception as e:
                    await self._send_json(writer, {"ok": False, "error": str(e)}, "400 Bad Request")
                await self._safe_close(writer)
                return

            if path == "/api/files/upload" and method == "POST":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_json(writer, {"error": "Unauthorized"}, "401 Unauthorized")
                    await self._safe_close(writer)
                    return
                req_path = (query.get("path") or [""])[0]
                fname = urllib.parse.unquote((query.get("filename") or [headers.get("x-filename", "upload.bin")])[0])
                try:
                    relpath = urllib.parse.unquote((query.get("relpath") or [""])[0])
                    dest = self.files.get_upload_destination(req_path, fname, for_cast=False, relpath=relpath)
                    written = await self._receive_stream_upload(reader, content_length, dest)
                    await self._send_json(writer, {"ok": True, "path": str(dest), "name": dest.name, "bytes": written})
                except Exception as e:
                    await self._send_json(writer, {"ok": False, "error": str(e)}, "400 Bad Request")
                await self._safe_close(writer)
                return

            # ---------------- API: Phone Mirror, Webcam/Mic, Multi-Monitor ----------------
            if path == "/api/phone-mirror/frame" and method == "POST":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_http(writer, "401 Unauthorized", "text/plain", b"Unauthorized")
                    await self._safe_close(writer)
                    return
                body = await reader.readexactly(content_length) if content_length > 0 else b""
                was_live = (time.time() - self.phone_mirror_ts < 4.0) and bool(self.phone_mirror_jpeg)
                self.phone_mirror_jpeg = body
                self.phone_mirror_ts = time.time()
                self._mirror_event.set(); self._mirror_event.clear()
                if not was_live:
                    await self.broadcast_dashboards({"type": "phone_mirror_status", "live": True})
                await self._send_json(writer, {"ok": True})
                await self._safe_close(writer)
                return

            if path == "/api/phone-mirror/audio" and method == "POST":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_http(writer, "401 Unauthorized", "text/plain", b"Unauthorized")
                    await self._safe_close(writer)
                    return
                sr = int((query.get("sr") or ["22050"])[0])
                body = await reader.readexactly(content_length) if content_length > 0 else b""
                if body:
                    await self.broadcast_dashboards({"type": "phone_mirror_audio", "sr": sr, "pcm": base64.b64encode(body).decode("ascii")})
                await self._send_json(writer, {"ok": True})
                await self._safe_close(writer)
                return

            if path == "/api/phone-mirror/mjpeg":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_http(writer, "401 Unauthorized", "text/plain", b"Unauthorized")
                    await self._safe_close(writer)
                    return
                async def _wait_m():
                    try: await asyncio.wait_for(self._mirror_event.wait(), timeout=1.5)
                    except asyncio.TimeoutError: pass
                await self._stream_event_mjpeg(writer, "syncoramirror", lambda: self.phone_mirror_jpeg, _wait_m)
                await self._safe_close(writer)
                return

            if path == "/api/av/status":
                await self._send_json(writer, self.av.get_status())
                await self._safe_close(writer)
                return

            if path == "/api/av/mic-monitor" and method == "POST":
                body = await reader.readexactly(content_length) if content_length > 0 else b"{}"
                data = json.loads(body.decode("utf-8") or "{}")
                self.av.set_mic_monitor(bool(data.get("enabled", False)))
                await self.broadcast_dashboards({"type": "av_status", "status": self.av.get_status()})
                await self._send_json(writer, {"ok": True, "mic_monitor": self.av.mic_monitor})
                await self._safe_close(writer)
                return

            if path == "/api/av/mic-record" and method == "POST":
                body = await reader.readexactly(content_length) if content_length > 0 else b"{}"
                data = json.loads(body.decode("utf-8") or "{}")
                if data.get("action") == "start":
                    self.av.start_mic_record()
                    await self.broadcast_dashboards({"type": "av_status", "status": self.av.get_status()})
                    await self._send_json(writer, {"ok": True, "recording": True})
                else:
                    wav = self.av.stop_mic_record()
                    await self.broadcast_dashboards({"type": "av_status", "status": self.av.get_status()})
                    await self._send_json(writer, {"ok": True, "recording": False, "bytes": len(wav)})
                await self._safe_close(writer)
                return

            if path == "/api/av/mic-recording.wav":
                if not self.av.last_wav:
                    await self._send_http(writer, "404 Not Found", "text/plain", b"No recording")
                else:
                    await self._send_http(writer, "200 OK", "audio/wav", self.av.last_wav, extra_headers=['Content-Disposition: inline; filename="syncora_mic_test.wav"'])
                await self._safe_close(writer)
                return

            if path == "/api/av/frame" and method == "POST":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_http(writer, "401 Unauthorized", "text/plain", b"Unauthorized")
                    await self._safe_close(writer)
                    return
                body = await reader.readexactly(content_length) if content_length > 0 else b""
                fc = (query.get("facing") or ["front"])[0].lower()
                prev_st = self.av.get_status()
                self.av.push_camera_frame(body, facing=fc)
                cur_st = self.av.get_status()
                if prev_st["front_live"] != cur_st["front_live"] or prev_st["back_live"] != cur_st["back_live"]:
                    await self.broadcast_dashboards({"type": "av_status", "status": cur_st})
                await self._send_json(writer, {"ok": True, "frames": self.av.frame_count})
                await self._safe_close(writer)
                return

            if path == "/api/av/mic" and method == "POST":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_http(writer, "401 Unauthorized", "text/plain", b"Unauthorized")
                    await self._safe_close(writer)
                    return
                sr = int((query.get("sr") or ["16000"])[0])
                body = await reader.readexactly(content_length) if content_length > 0 else b""
                lvl = self.av.push_mic_pcm(body, sample_rate=sr)
                st = self.av.get_status()
                st["mic_level"] = lvl
                await self.broadcast_dashboards({"type": "av_status", "status": st})
                await self._send_json(writer, {"ok": True, "level": lvl})
                await self._safe_close(writer)
                return

            if path == "/api/av/cam.mjpeg":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_http(writer, "401 Unauthorized", "text/plain", b"Unauthorized")
                    await self._safe_close(writer)
                    return
                facing = (query.get("facing") or [""])[0].lower()
                def _get_cam():
                    if facing == "front": return self.av.latest_front_jpeg
                    if facing == "back": return self.av.latest_back_jpeg
                    return self.av.latest_jpeg
                await self._stream_event_mjpeg(writer, "syncoracam", _get_cam, lambda: self.av.wait_next_frame(1.2))
                await self._safe_close(writer)
                return

            if path == "/api/screen/monitors":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_json(writer, {"error": "Unauthorized"}, "401 Unauthorized")
                    await self._safe_close(writer)
                    return
                await self._send_json(writer, {"monitors": list_monitors(), "position": self.monitor_position})
                await self._safe_close(writer)
                return

            if path == "/api/screen/frame":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_http(writer, "401 Unauthorized", "text/plain", b"Unauthorized")
                    await self._safe_close(writer)
                    return
                q = int((query.get("q") or ["65"])[0])
                w = int((query.get("w") or ["1280"])[0])
                mon = int((query.get("monitor") or ["0"])[0])
                frame = await asyncio.to_thread(capture_screen_jpeg, w, q, mon)
                if not frame:
                    await self._send_http(writer, "503 Service Unavailable", "text/plain", b"Install Pillow for Screen Streaming")
                else:
                    await self._send_http(writer, "200 OK", "image/jpeg", frame)
                await self._safe_close(writer)
                return

            if path == "/api/screen/mjpeg":
                if not self._is_authorized(query, peer_ip, allow_local=True):
                    await self._send_http(writer, "401 Unauthorized", "text/plain", b"Unauthorized")
                    await self._safe_close(writer)
                    return
                fps = int((query.get("fps") or ["12"])[0])
                q = int((query.get("q") or ["60"])[0])
                w = int((query.get("w") or ["1280"])[0])
                mon = int((query.get("monitor") or ["0"])[0])
                await self._stream_pc_screen_mjpeg(writer, fps=fps, quality=q, max_width=w, monitor=mon)
                await self._safe_close(writer)
                return

            # ---------------- Static UI & Assets ----------------
            if path == "/dashboard":
                df = WEB_DIR / "dashboard.html"
                if not df.is_file():
                    await self._send_http(writer, "404 Not Found", "text/html; charset=utf-8", f"<h2>dashboard.html not found in {WEB_DIR}</h2>".encode())
                else:
                    await self._send_http(writer, "200 OK", "text/html; charset=utf-8", df.read_bytes())
                await self._safe_close(writer)
                return

            if path in ("/", "/index.html", "/phone"):
                pf = WEB_DIR / "phone.html"
                if not pf.is_file():
                    await self._send_http(writer, "404 Not Found", "text/html; charset=utf-8", f"<h2>phone.html not found in {WEB_DIR}</h2>".encode())
                else:
                    await self._send_http(writer, "200 OK", "text/html; charset=utf-8", pf.read_bytes())
                await self._safe_close(writer)
                return

            if path.startswith("/assets/"):
                rel = path[len("/assets/"):]
                asset_path = (ASSETS_DIR / rel).resolve()
                if str(asset_path).startswith(str(ASSETS_DIR.resolve())) and asset_path.is_file():
                    ctype, _ = mimetypes.guess_type(str(asset_path))
                    await self._send_http(writer, "200 OK", ctype or "application/octet-stream", asset_path.read_bytes())
                    await self._safe_close(writer)
                    return

            await self._send_http(writer, "404 Not Found", "text/plain", b"Not Found")
            await self._safe_close(writer)
        except (asyncio.IncompleteReadError, ConnectionResetError, ConnectionAbortedError, BrokenPipeError):
            pass
        except Exception as exc:
            print(f"[Syncora HTTP Error] {exc}")
            traceback.print_exc()
            try:
                await self._send_json(writer, {"error": f"Syncora Error: {exc}"}, "500 Internal Server Error")
            except Exception:
                pass
            await self._safe_close(writer)

    async def handle_ws(self, reader, writer, role: str, peer_ip: str):
        cid = secrets.token_hex(6)
        client = WebSocketClient(reader, writer, cid, role, peer_ip)
        self.clients[cid] = client

        if role == "screen":
            # Dedicated binary JPEG screen socket — closes immediately when user exits Screen tab!
            try:
                while not client.closed:
                    raw = await client.recv_message()
                    if raw is None:
                        break
                    try:
                        m = json.loads(raw)
                    except json.JSONDecodeError:
                        continue
                    if m.get("type") == "screen_req":
                        mon = max(0, int(m.get("monitor", 1)) - 1)
                        q = int(m.get("q", 78))
                        mw = int(m.get("w", 1440))
                        jpeg = await asyncio.to_thread(capture_screen_jpeg, mw, q, mon)
                        if jpeg:
                            await client.send_binary(jpeg)
            finally:
                self.clients.pop(cid, None)
                await self._safe_close(writer)
            return

        if role == "phone":
            # Remove any stale previous socket from the same IP so device list stays clean
            for old_id, old_c in list(self.clients.items()):
                if old_id != cid and old_c.role == "phone" and old_c.ip == peer_ip:
                    old_c.closed = True
                    self.clients.pop(old_id, None)
            self.log_event(f"Phone connected ({peer_ip})", "connect")
            self.notifier.show_toast("Phone Connected", f"Device at {peer_ip} is now connected.", "#34d399")
            await self.notify_device_list()
            await client.send_json({
                "type": "welcome", "hostname": self.pc_name,
                "clipboard": self.last_clipboard, "history": self.clipboard_history,
                "file_settings": self.files.get_settings(), "screen_stream_ready": HAS_PIL,
                "monitors": list_monitors(), "monitor_position": self.monitor_position,
            })
        else:
            await client.send_json({
                "type": "init_dashboard", "phones": self.get_connected_phones(),
                "activity": self.activity_log, "file_settings": self.files.get_settings(),
                "av_status": self.av.get_status(),
                "phone_mirror_live": (time.time() - self.phone_mirror_ts < 4.0) and bool(self.phone_mirror_jpeg),
            })

        try:
            while not client.closed:
                try:
                    raw = await asyncio.wait_for(client.recv_message(), timeout=35.0)
                except asyncio.TimeoutError:
                    if role == "phone":
                        break
                    continue
                if raw is None:
                    break
                try:
                    msg = json.loads(raw)
                except json.JSONDecodeError:
                    continue
                await self.dispatch_ws_message(client, msg)
        finally:
            self.clients.pop(cid, None)
            await self._safe_close(writer)
            if role == "phone":
                self.audio_subscribers.discard(client)
                if not self.audio_subscribers:
                    self._audio_stop.set()
                self.av.stop_camera()
                self.av.stop_mic()
                await self.broadcast_dashboards({"type": "av_status", "status": self.av.get_status()})
                self.log_event(f"Phone disconnected ({client.device_name})", "disconnect")
                self.ftp_bridge.clear_target()
                self.notifier.show_toast("Phone Disconnected", f"{client.device_name} disconnected.", "#f87171")
                await self.notify_device_list()

    async def dispatch_ws_message(self, client: WebSocketClient, msg: dict):
        mtype = msg.get("type", "")
        if mtype == "ping":
            await client.send_json({"type": "pong", "t": msg.get("t", 0)})
            return
        if mtype == "av_cmd" and client.role == "dashboard":
            await self.broadcast_phones(msg)
            return
        if mtype == "screen_req":
            mon = max(0, int(msg.get("monitor", 1)) - 1)
            q = int(msg.get("q", 78))
            mw = int(msg.get("w", 1440))
            jpeg = await asyncio.to_thread(capture_screen_jpeg, mw, q, mon)
            if jpeg:
                await client.send_json({"type": "screen_frame", "data": base64.b64encode(jpeg).decode("ascii")})
            return
        if mtype == "hello":
            client.device_name = str(msg.get("device_name", "Phone"))[:40]
            if msg.get("phone_server_url"):
                client.phone_server_url = str(msg["phone_server_url"])[:120]
                client.phone_server_token = str(msg.get("phone_server_token", ""))[:80]
                self.ftp_bridge.set_target(client.phone_server_url, client.phone_server_token, client.device_name)
            await self.notify_device_list()
            return
        if mtype == "cam_frame":
            b64 = msg.get("data", "")
            if b64:
                was_live = self.av.cam_active
                self.av.push_camera_frame(base64.b64decode(b64))
                if not was_live:
                    await self.broadcast_dashboards({"type": "av_status", "status": self.av.get_status()})
            return
        if mtype == "mic_audio":
            b64 = msg.get("data", "")
            if b64:
                raw = base64.b64decode(b64)
                self.av.push_mic_pcm(raw, sample_rate=int(msg.get("sr", 16000)))
                lvl = 0
                try:
                    n = len(raw) // 2
                    if n > 0:
                        samples = struct.unpack(f"<{n}h", raw[:n * 2])
                        rms = (sum(s * s for s in samples) / n) ** 0.5
                        lvl = min(100, int((rms / 12000.0) * 100))
                except Exception:
                    pass
                self._last_mic_level = lvl
                st = self.av.get_status()
                st["mic_level"] = lvl
                await self.broadcast_dashboards({"type": "av_status", "status": st})
            return
        if mtype == "phone_screen_frame":
            b64 = msg.get("data", "")
            if b64:
                was_live = (time.time() - self.phone_mirror_ts < 4.0) and bool(self.phone_mirror_jpeg)
                self.phone_mirror_jpeg = base64.b64decode(b64)
                self.phone_mirror_ts = time.time()
                self._mirror_event.set(); self._mirror_event.clear()
                if not was_live:
                    await self.broadcast_dashboards({"type": "phone_mirror_status", "live": True})
            return
        if mtype == "phone_screen_stop":
            self.phone_mirror_ts = 0.0
            await self.broadcast_dashboards({"type": "phone_mirror_status", "live": False})
            return
        if mtype == "pc_audio_start":
            self.audio_subscribers.add(client)
            self._ensure_pc_audio_thread(asyncio.get_running_loop())
            return
        if mtype == "pc_audio_stop":
            self.audio_subscribers.discard(client)
            if not self.audio_subscribers:
                self._audio_stop.set()
            return
        if mtype == "av_stop":
            tgt = msg.get("target", "")
            if tgt == "cam_front":
                self.av.stop_camera("front")
            elif tgt == "cam_back":
                self.av.stop_camera("back")
            elif tgt in ("cam", "all"):
                self.av.stop_camera("all")
            if msg.get("target") in ("mic", "all"):
                self.av.stop_mic()
            await self.broadcast_dashboards({"type": "av_status", "status": self.av.get_status()})
            return
        if mtype == "mouse_move":
            self.engine.move_mouse(msg.get("dx", 0), msg.get("dy", 0))
            return
        if mtype == "touch_abs":
            act = msg.get("action", "click")
            btn = msg.get("button", "left")
            self.engine.touch_absolute(msg.get("nx", 0.5), msg.get("ny", 0.5), act, btn)
            if btn == "left" and act in ("click", "up"):
                asyncio.create_task(self._check_focus_after_click(client))
            return
        if mtype == "mouse_btn":
            act = msg.get("action", "click")
            btn = msg.get("button", "left")
            self.engine.mouse_button(btn, act)
            if btn == "left" and act in ("click", "up"):
                asyncio.create_task(self._check_focus_after_click(client))
            return
        if mtype == "mouse_scroll":
            self.engine.mouse_scroll(msg.get("dy", 0), msg.get("dx", 0))
            return
        if mtype == "type_text":
            text = str(msg.get("text", ""))
            if text:
                self.engine.type_unicode_text(text)
            return
        if mtype == "key":
            self.engine.press_key(str(msg.get("key", "")), msg.get("count", 1))
            return
        if mtype == "key_state":
            self.engine.key_state(str(msg.get("key", "")), str(msg.get("state", "down")))
            return
        if mtype == "hotkey":
            combo = str(msg.get("combo", ""))
            if combo:
                self.engine.press_hotkey(combo)
            return
        if mtype == "clipboard_set":
            text = str(msg.get("text", ""))
            if text:
                self.last_clipboard = text
                self.engine.set_clipboard(text)
                self.record_clipboard(text, "phone")
                await self.broadcast_phones({"type": "clipboard_update", "text": text, "source": "phone", "history": self.clipboard_history})
            return
        if mtype == "clipboard_get":
            cur = self.engine.get_clipboard()
            self.last_clipboard = cur
            await client.send_json({"type": "clipboard_update", "text": cur, "source": "pc", "history": self.clipboard_history})

    async def _check_focus_after_click(self, client: WebSocketClient):
        await asyncio.sleep(0.09)
        if not client.closed and self.engine.is_text_input_focused():
            await client.send_json({"type": "input_focus", "focused": True})

    def _ensure_pc_audio_thread(self, loop: asyncio.AbstractEventLoop):
        if self._audio_thread and self._audio_thread.is_alive():
            return
        self._audio_stop.clear()

        def _send_pcm(pcm16_bytes: bytes, sr: int):
            b64 = base64.b64encode(pcm16_bytes).decode("ascii")
            msg = json.dumps({"type": "pc_audio", "sr": sr, "pcm": b64})
            for c in list(self.audio_subscribers):
                if not c.closed:
                    asyncio.run_coroutine_threadsafe(c.send_text(msg), loop)

        def _worker():
            # Path 1: Try pyaudiowpatch (native Windows WASAPI loopback — works without Stereo Mix!)
            try:
                import pyaudiowpatch as pyaudio
                import numpy as np
                pa = pyaudio.PyAudio()
                try:
                    wasapi = pa.get_host_api_info_by_type(pyaudio.paWASAPI)
                    def_spk = pa.get_device_info_by_index(wasapi["defaultOutputDevice"])
                    loopback = None
                    for dev in pa.get_loopback_device_info_generator():
                        if def_spk["name"] in dev["name"]:
                            loopback = dev
                            break
                    if loopback:
                        sr = int(loopback["defaultSampleRate"])
                        ch = max(1, int(loopback["maxInputChannels"]))
                        frames = int(sr * 0.06)
                        stream = pa.open(format=pyaudio.paInt16, channels=ch, rate=sr, input=True,
                                         input_device_index=loopback["index"], frames_per_buffer=frames)
                        asyncio.run_coroutine_threadsafe(self.broadcast_phones({"type": "pc_audio_status", "ok": True}), loop)
                        while not self._audio_stop.is_set() and self.audio_subscribers:
                            raw = stream.read(frames, exception_on_overflow=False)
                            if ch > 1:
                                arr = np.frombuffer(raw, dtype="<i2").reshape(-1, ch)
                                raw = arr.mean(axis=1).astype("<i2").tobytes()
                            _send_pcm(raw, sr)
                        stream.stop_stream(); stream.close()
                        return
                finally:
                    pa.terminate()
            except Exception:
                pass

            # Path 2: Safe sounddevice scan (NEVER pass device = -1!)
            try:
                import sounddevice as sd
                import numpy as np
            except Exception:
                asyncio.run_coroutine_threadsafe(
                    self.broadcast_phones({"type": "pc_audio_status", "ok": False, "reason": "Run Setup_Virtual_Cam_Mic.bat (or pip install pyaudiowpatch) for PC audio."}),
                    loop,
                )
                return

            sr = 22050
            block = 1323
            stream = None
            try:
                devs = sd.query_devices()
                chosen = None
                fallback = None
                for idx, d in enumerate(devs):
                    if d.get("max_input_channels", 0) > 0:
                        nm = str(d.get("name", "")).lower()
                        if any(k in nm for k in ("stereo mix", "loopback", "cable output", "what u hear", "wave out")):
                            chosen = idx
                            break
                        if fallback is None:
                            fallback = idx
                if chosen is None:
                    def_in = sd.default.device[0] if isinstance(sd.default.device, (list, tuple)) else sd.default.device
                    chosen = def_in if (isinstance(def_in, int) and def_in >= 0) else fallback
                if chosen is None or chosen < 0:
                    asyncio.run_coroutine_threadsafe(
                        self.broadcast_phones({"type": "pc_audio_status", "ok": False, "reason": "No PC audio loopback device found. Install pyaudiowpatch or enable Stereo Mix."}),
                        loop,
                    )
                    return

                def _cb(indata, frames, time_info, status):
                    if self._audio_stop.is_set() or not self.audio_subscribers:
                        return
                    try:
                        mono = indata[:, 0] if indata.ndim > 1 else indata
                        pcm16 = np.clip(mono * 32767.0, -32768, 32767).astype("<i2").tobytes()
                        _send_pcm(pcm16, sr)
                    except Exception:
                        pass

                stream = sd.InputStream(device=chosen, channels=1, samplerate=sr, blocksize=block, dtype="float32", callback=_cb)
                stream.start()
                asyncio.run_coroutine_threadsafe(self.broadcast_phones({"type": "pc_audio_status", "ok": True}), loop)
                while not self._audio_stop.is_set() and self.audio_subscribers:
                    time.sleep(0.15)
            except Exception as e:
                asyncio.run_coroutine_threadsafe(
                    self.broadcast_phones({"type": "pc_audio_status", "ok": False, "reason": f"PC audio unavailable: {e}"}),
                    loop,
                )
            finally:
                try:
                    if stream:
                        stream.stop(); stream.close()
                except Exception:
                    pass

        self._audio_thread = threading.Thread(target=_worker, daemon=True)
        self._audio_thread.start()

    async def start(self, open_browser: bool = True):
        loop = asyncio.get_running_loop()
        self._server = await asyncio.start_server(self.handle_connection, self.host, self.port)
        self._clip_task = asyncio.create_task(self.clipboard_watcher())
        self.ftp_bridge.start()
        try:
            self._udp_transport, _ = await loop.create_datagram_endpoint(
                lambda: DiscoveryProtocol(self),
                local_addr=("0.0.0.0", DISCOVERY_PORT),
                allow_broadcast=True,
            )
        except Exception as e:
            print(f"[Syncora] UDP Auto-Discovery skipped: {e}")

        dash_url = f"http://localhost:{self.port}/dashboard"
        print("=" * 64)
        print("   SYNCORA v1.0.0 - Complete All-in-One Phone to PC Suite")
        print("=" * 64)
        print(f"   PC Name      : {self.pc_name}")
        print(f"   PC Dashboard : {dash_url}")
        print(f"   Phone URL    : {self.base_url}")
        print(f"   Auto-Scan    : UDP Port {DISCOVERY_PORT} (Active)")
        print(f"   Web UI Dir   : {WEB_DIR} (dashboard.html: {'OK' if (WEB_DIR / 'dashboard.html').is_file() else 'MISSING!'})")
        print("=" * 64)
        if open_browser:
            try:
                webbrowser.open(dash_url)
            except Exception:
                pass
        async with self._server:
            await self._server.serve_forever()


def main():
    parser = argparse.ArgumentParser(description="Syncora v1.0.0 PC Companion Server")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--no-browser", action="store_true")
    args = parser.parse_args()
    srv = SyncoraServer(port=args.port)
    try:
        asyncio.run(srv.start(open_browser=not args.no_browser))
    except KeyboardInterrupt:
        print("\nSyncora stopped cleanly.")


if __name__ == "__main__":
    main()
