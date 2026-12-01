@echo off
title Syncora — Connect Phone via USB (No Wi-Fi Needed)
echo ============================================================
echo    SYNCORA — USB Wired Mode (Works Without Wi-Fi!)
echo ============================================================
echo.
echo 1. Connect your Android phone to this PC with a USB cable.
echo 2. Enable "USB Debugging" in Phone Developer Options.
echo 3. Setting up ADB reverse tunnel (port 8765)...
echo.
adb reverse tcp:8765 tcp:8765
if %errorlevel% neq 0 (
    echo.
    echo [!] ADB not found or phone not authorized.
    echo     Install Android Platform Tools (adb) and allow USB Debugging on phone.
    pause
    exit /b 1
)
echo.
echo [OK] USB Tunnel Active!
echo Open Syncora App on your phone and enter IP:  127.0.0.1
echo Then tap Connect (no Wi-Fi required!).
echo ============================================================
pause
