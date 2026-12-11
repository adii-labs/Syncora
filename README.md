# Syncora v2.0.0 — Pure C++17 Native Phone ↔ PC Companion Suite

Ultra-lightweight, zero-dependency **C++17** PC server (~500 KB–2 MB single executable, **< 2 MB idle RAM**, **0% idle CPU**) + **C++ DirectShow Virtual Camera DLL** + **Kotlin Android App**.

## Highlights (v2.0.0 C++ Edition)
- **Single Native `Syncora.exe`**: Zero Python, zero `pip`, zero external runtime. Both `dashboard.html` and `phone.html` are embedded inside the executable.
- **System Tray + Start with PC Boot (ON/OFF)**: Runs silently in Windows System Tray with a 1-click **Start with Windows** toggle (also available in Dashboard Settings, no Admin needed). Cross-platform startup support for Linux & macOS.
- **All Features Included**:
  - Trackpad, 104-key Keyboard, Unicode Hindi typing, **Media & Volume Quick Bar** (Vol-/Mute/Vol+/Prev/Play/Next), Two-way Clipboard.
  - Full PC File Manager + HTTP 206 Streaming + **Zero-RAM-Spike FTP Phone Explorer** (`ftp://127.0.0.1:2121/`) with automatic **USB `127.0.0.1:8766` fallback**.
  - Multi-Monitor PC Screen & Touch-Screen + Secondary Display support (`drivers/Setup_Second_Monitor.bat`).
  - Phone Webcam → Native C++ `SyncoraVirtualCam.dll` (Shared Memory) + **Virtual Mic** (VB-Cable `CABLE Input`, Gain boost, Noise Gate, Mute, optional Test Mic speaker monitor, capped WAV recorder).
  - Phone Screen Mirror (auto landscape/portrait rotation + audio).
  - All Connection Types: Nearby Auto-Scan (UDP 8767), USB Cable (`drivers/Connect_USB.bat`), Manual IP, QR Code, 6-digit OTP (rate-limited + 2-min expiry), PIN, and **Persistent Trusted Token Auto-Reconnect**.

## How to Build
- **Automatic (Recommended — GitHub Actions)**: Push this repo to GitHub → open **Actions** tab → download **`Syncora-Windows-CPP-Portable`** (`Syncora.exe` + `SyncoraVirtualCam.dll`) and **`Syncora-Android-APK`**.
- **Manual on Windows**: Open *x64 Native Tools Command Prompt for VS* → `cd pc-server-cpp` → run `build_windows.bat`.
- **Manual on Linux / macOS**: `cd pc-server-cpp && ./build_linux.sh`.
