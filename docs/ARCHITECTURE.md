# Syncora v1.0.0 — System Architecture & Protocol Guide

## High-Level Topology (100% Local LAN)

```text
+-----------------------------------+          Local Wi-Fi / Hotspot          +------------------------------------+
|       Windows PC (pc-server)      | <=====================================> |    Phone (Android App / Browser)   |
|  syncora_server.py (Port 8765)    |                                         |                                    |
|  - HTTP Static & REST API         |  WS /ws (Trackpad, Keyboard, Clipboard, |  - Dark-mode Companion UI          |
|  - RFC 6455 WebSocket Hub         |          Touch-Screen, Phone Control)   |  - PhoneFileServer.kt (Port 8766)  |
|  - win_input.py (user32.dll)      |  HTTP 206 Range (Two-Way Movie Stream)  |  - CameraMicStreamer.kt            |
|  - file_manager.py (PC Explorer)  |  MJPEG (PC Screen <-> Phone Mirror)     |  - PhoneScreenCapture.kt           |
|  - screen_stream.py (Multi-Mon)   |  POST /api/av/* (Webcam & Mic PCM)      |  - SyncoraAccessibilityService.kt  |
|  - av_bridge.py (OBS + VB-Cable)  |                                         |                                    |
+-----------------------------------+                                         +------------------------------------+
```

## Security Model
1. **Per-Session Ephemeral Credentials:** Every launch of `syncora_server.py` generates a fresh 128-bit URL-safe `token` and 6-digit numeric `pin`.
2. **Localhost-Only Sensitive Controls:** `/api/settings` (PC File Access toggle) is restricted strictly to `127.0.0.1` / `::1`.
3. **Path-Traversal Guard:** Both `file_manager.py` (PC) and `PhoneFileServer.kt` (Android) canonicalize paths and reject requests escaping the permitted root.

## WebSocket Message Protocol (`/ws`)
| `type` | Direction | Payload |
| :--- | :--- | :--- |
| `mouse_move` | Phone → PC | `{ dx, dy }` |
| `mouse_btn` | Phone → PC | `{ button: "left"\|"right"\|"middle", action: "click"\|"double"\|"down"\|"up" }` |
| `mouse_scroll` | Phone → PC | `{ dx, dy }` |
| `touch_abs` | Phone → PC | `{ nx, ny, action, button }` (normalized `0.0..1.0`) |
| `type_text` | Phone → PC | `{ text }` (full UTF-16LE Unicode: Hindi, English, Emoji) |
| `key` / `hotkey` | Phone → PC | `{ key, count }` / `{ combo: "ctrl+v" }` |
| `clipboard_set` / `clipboard_update` | Two-Way | `{ text, source, history }` |
| `cam_frame` / `mic_audio` | Phone → PC | `{ data: base64, sr }` |
| `phone_control` | PC → Phone | `{ action: "tap"\|"swipe"\|"system", nx, ny, key }` |
