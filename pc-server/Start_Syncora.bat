@echo off
title Syncora v1.0.0 - Phone <-> PC Companion
cd /d "%~dp0"
echo ========================================================
echo    Starting SYNCORA v1.0.0 — Phone ^<--^> PC Companion
echo ========================================================
echo.
where python >nul 2>nul
if %errorlevel% neq 0 (
    echo [ERROR] Python 3 not found! Please install Python 3 from python.org
    pause
    exit /b 1
)
echo Tip: Agar Windows Firewall popup aaye toh "Allow access" click karein.
echo.
python syncora_server.py
pause
