@echo off
title Build Syncora.exe (Pure C++17 Native)
echo Compiling Syncora.exe (MSVC x64, /O2, Windows Subsystem)...
cl /O2 /EHsc /std:c++17 /DUNICODE /D_UNICODE syncora_server.cpp ws2_32.lib user32.lib gdi32.lib gdiplus.lib shell32.lib advapi32.lib ole32.lib winmm.lib /Fe:Syncora.exe /link /SUBSYSTEM:WINDOWS /ENTRY:mainCRTStartup
if errorlevel 1 (
    echo [!] Build failed. Run from "x64 Native Tools Command Prompt for VS".
    pause
    exit /b 1
)
echo [OK] Built Syncora.exe successfully!
pause
