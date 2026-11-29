@echo off
title Syncora - Phase 4 Virtual Webcam & Mic Setup
echo ============================================================
echo    SYNCORA — Virtual Webcam ^& Virtual Microphone Setup
echo ============================================================
echo.
echo Step 1: Installing optional Python bridge packages...
echo (pillow, numpy, pyvirtualcam, sounddevice)
echo.
pip install --upgrade pillow numpy pyvirtualcam sounddevice
echo.
echo ============================================================
echo Step 2: Windows Virtual Drivers (One-Time Install)
echo ============================================================
echo  1. Virtual Webcam : Install OBS Studio (includes OBS Virtual Camera)
echo     https://obsproject.com/
echo  2. Virtual Mic    : Install VB-Audio Virtual Cable
echo     https://vb-audio.com/Cable/
echo.
echo After installing both, restart Start_Syncora.bat!
echo In Zoom / Google Meet / Teams:
echo  - Camera     -> Select "OBS Virtual Camera"
echo  - Microphone -> Select "CABLE Output (VB-Audio Virtual Cable)"
echo ============================================================
pause
