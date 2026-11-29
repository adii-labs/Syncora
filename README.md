<p align="center">
  <img src="assets/syncora_logo_512.png" alt="Syncora Logo" width="128" />
</p>

<h1 align="center">Syncora</h1>

<p align="center">
  <strong>All-in-One Open-Source Phone ↔ PC Companion Suite</strong><br/>
  Zero-friction local Wi-Fi / Hotspot bridge for Input, Files, Movie Streaming, Touch-Screen Display, Virtual Webcam/Mic, Phone Control & Secondary Monitor.
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Release-v1.0.0-06b6d4?style=for-the-badge" alt="Release v1.0.0" />
  <img src="https://img.shields.io/badge/PC-Python%203.8%2B-6366f1?style=for-the-badge" alt="Python" />
  <img src="https://img.shields.io/badge/Android-Kotlin%20Native-10b981?style=for-the-badge" alt="Kotlin" />
  <img src="https://img.shields.io/badge/License-MIT-f59e0b?style=for-the-badge" alt="License" />
</p>

---

## What's Inside Syncora v1.0.0

| Module | Capabilities | Status |
| :--- | :--- | :--- |
| **1. Core Link & Input Suite** | 1-second QR + 6-digit PIN pairing, Wireless Trackpad (multi-touch gestures), Remote Keyboard + **Phone Voice Typing (Hindi & English Unicode)**, Two-Way Live Clipboard Sync | ✅ **Live** |
| **2. Two-Way Files & Movie Streaming** | Toggleable PC File Explorer on Phone (Home / All Drives), **HTTP 206 Range Movie Streaming (PC → Phone)**, and **Cast Phone Movie → PC Cinema Player** | ✅ **Live** |
| **3. Native Android Storage & Touch-Screen** | Embedded Kotlin `PhoneFileServer` (browse all Phone folders on PC like FTP/Explorer + stream Phone movies on PC) + **Live PC Screen on Phone (Touch-Screen Click/Drag Mode)** | ✅ **Live** |
| **4. Virtual Webcam & Microphone** | Stream Phone Camera (Front/Back) & Microphone to PC Dashboard, OBS (`/api/av/cam.mjpeg`), **OBS Virtual Camera** (Zoom/Meet/Teams), and **VB-Audio Virtual Cable** | ✅ **Live** |
| **5. Phone Mirror Control & 2nd Monitor** | Mirror Phone screen inside PC Dashboard & control via PC mouse (`MediaProjection` + `SyncoraAccessibilityService`) + **Multi-Monitor / Secondary Backup Monitor Mode** | ✅ **Live** |

## Repository Structure

```text
Syncora/
├── README.md
├── LICENSE
├── .gitignore
├── assets/                   # Official Syncora logos & Windows .ico icon
├── docs/                     # Architecture & notes
├── pc-server/                # Python 3 PC Engine
│   ├── syncora_server.py     # Main async HTTP/WebSocket server (v1.0.0)
│   ├── win_input.py          # Windows user32.dll mouse, absolute touch, Unicode typing & clipboard
│   ├── file_manager.py       # Secure two-way file browser & HTTP 206 Range media streamer
│   ├── screen_stream.py      # Multi-monitor Windows screen capture (Primary + 2nd Virtual Display)
│   ├── av_bridge.py          # Virtual Webcam (pyvirtualcam/MJPEG) & Virtual Mic (sounddevice/VB-Cable)
│   ├── qr_svg.py             # Pure-Python ISO/IEC 18004 QR SVG generator
│   └── Start_Syncora.bat     # 1-click Windows launcher
├── web-client/               # Dark-mode PC Dashboard & Mobile-First Phone Companion UI
│   ├── dashboard.html        # PC Dashboard (QR, Phone Mirror & Control, Webcam/Mic, Storage, Cinema)
│   └── phone.html            # Phone Companion (Trackpad, Multi-Monitor Touch Screen, Voice KB, Files, Clipboard)
├── android-app/              # Native Kotlin Android Studio Project (v1.0.0)
│   ├── settings.gradle.kts
│   ├── build.gradle.kts
│   └── app/
│       ├── build.gradle.kts
│       └── src/
│           ├── AndroidManifest.xml
│           ├── MainActivity.kt
│           ├── PhoneFileServer.kt
│           ├── SyncoraBridgeService.kt
│           ├── CameraMicStreamer.kt
│           ├── PhoneScreenCapture.kt
│           └── SyncoraAccessibilityService.kt
└── drivers/                  # Optional Windows virtual driver setup helpers
    ├── Setup_Virtual_Cam_Mic.bat
    ├── WEBCAM_MIC_SETUP.md
    ├── Setup_Second_Monitor.bat
    └── SECOND_MONITOR_SETUP.md
```

## Quick Start

1. **Windows PC:** Double-click **`pc-server/Start_Syncora.bat`** (Python 3.8+ required; allow Windows Firewall when prompted).
2. **Phone (Instant Browser):** Scan the QR code on `http://localhost:8765/dashboard` (same Wi-Fi/Hotspot).
3. **Phone (Native Android App):** Open `android-app/` in **Android Studio**, build & install to unlock full Phone Storage Explorer, Native Mic/Camera streaming, and PC-to-Phone Mirror Control.
4. **Optional Drivers:** Run `drivers/Setup_Virtual_Cam_Mic.bat` (OBS Virtual Cam + VB-Cable) or `drivers/Setup_Second_Monitor.bat` (Windows Virtual Display Driver IDD).

## License

Released under the [MIT License](LICENSE).
