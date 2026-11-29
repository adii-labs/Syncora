@echo off
title Syncora v1.0.0 - Secondary Monitor Setup
echo ============================================================
echo    SYNCORA v1.0.0 — Secondary / Backup Monitor Setup
echo ============================================================
echo.
echo Step 1: Ensuring Pillow is installed for fast screen capture...
pip install --upgrade pillow
echo.
echo Step 2: To add a TRUE Extended 2nd Virtual Monitor on Windows 10/11:
echo  - Install the open-source Virtual Display Driver (IDD):
echo    https://github.com/VirtualDrivers/Virtual-Display-Driver/releases
echo  - After installing, open Windows Display Settings and select
echo    "Extend these displays".
echo  - Then in Syncora Phone App -> Screen tab -> choose "Monitor 2"!
echo ============================================================
pause
