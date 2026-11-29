# Syncora — Virtual Webcam & Microphone Setup Guide (Phase 4)

Use your Android Phone's high-resolution Camera and Microphone as a real Windows PC Webcam & Microphone in **Zoom, Google Meet, Microsoft Teams, Discord, OBS, and Chrome**.

## 1. One-Time Windows Setup
1. Double-click **`drivers/Setup_Virtual_Cam_Mic.bat`** to install the lightweight Python audio/video bridges (`pillow`, `numpy`, `pyvirtualcam`, `sounddevice`).
2. **For Virtual Webcam:** Install **OBS Studio** (free & open-source) — it installs the signed Windows **OBS Virtual Camera** driver automatically.
3. **For Virtual Microphone:** Install **VB-Audio Virtual Cable** (free) — Syncora automatically detects `CABLE Input` and routes your Phone's live mic audio into it.

## 2. How to Use
1. Start **`pc-server/Start_Syncora.bat`** and connect your Phone via QR code (or Syncora Android App).
2. On your Phone, open the **Cam/Mic** controls and tap **Start Camera** (Front or Back) and/or **Start Mic**.
3. On your PC Dashboard, you'll immediately see the live camera feed and live voice VU meter.
4. In **Zoom / Google Meet / Chrome / OBS**:
   - **Camera:** Choose **`OBS Virtual Camera`**
   - **Microphone:** Choose **`CABLE Output (VB-Audio Virtual Cable)`**

> **Note:** Even without installing OBS or VB-Cable, the live Phone Camera feed works immediately in the Syncora PC Dashboard and at `http://localhost:8765/api/av/cam.mjpeg`!
