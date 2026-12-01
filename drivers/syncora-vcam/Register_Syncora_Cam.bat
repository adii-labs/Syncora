@echo off
title Syncora — Register Native Virtual Cameras (No OBS Needed!)
echo ============================================================
echo   SYNCORA — Native C++ Virtual Camera Installer
echo   Registers: "Syncora Front Camera" ^& "Syncora Back Camera"
echo ============================================================
echo.
if not exist "%~dp0SyncoraVirtualCam.dll" (
    echo [!] SyncoraVirtualCam.dll not found in this folder!
    echo     Download it from GitHub Actions -> "Build Windows Virtual Camera DLL"
    echo     and place SyncoraVirtualCam.dll right next to this .bat file.
    pause
    exit /b 1
)
regsvr32 "%~dp0SyncoraVirtualCam.dll"
echo.
echo Done! Restart Chrome / Zoom / Meet — you will now see:
echo   - Syncora Front Camera
echo   - Syncora Back Camera
pause
