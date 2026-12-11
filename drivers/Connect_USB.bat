@echo off
title Syncora v1.1.0 - USB Cable Direct Connect
color 0B
echo ================================================================
echo   SYNCORA - USB CABLE ZERO-LATENCY DIRECT CONNECT
echo ================================================================
echo.
echo 1. Connect your Android phone to PC using a USB cable.
echo 2. Enable "USB Debugging" in Android Developer Options.
echo 3. Setting up ADB tunnels (Port 8765 PC Server + Port 8766 Phone Explorer)...
echo.
adb reverse tcp:8765 tcp:8765
if errorlevel 1 (
    echo [!] ADB failed or phone not detected.
    echo     Install Android Platform Tools (adb) and allow USB Debugging on phone.
    pause
    exit /b 1
)
adb forward tcp:8766 tcp:8766
echo.
echo [OK] USB Tunnels Active!
echo      - Phone -^> PC Server       : http://127.0.0.1:8765 (Reverse)
echo      - PC File Explorer -^> Phone: http://127.0.0.1:8766 (Forward)
echo      Now open Syncora on your phone — it will detect USB automatically!
echo ================================================================
pause
