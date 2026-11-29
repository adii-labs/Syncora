"""
Syncora — Phase 4 Virtual Webcam & Virtual Microphone Bridge
Receives live camera JPEG frames and 16kHz PCM audio chunks from Phone over LAN:
  - Re-broadcasts live camera feed as MJPEG (/api/av/cam.mjpeg) for PC Dashboard & OBS
  - Automatically feeds frames into Windows Virtual Webcam (OBS Virtual Camera via pyvirtualcam) when installed
  - Automatically routes Phone Mic PCM audio into VB-Audio Virtual Cable (via sounddevice) when installed
  - Computes real-time audio VU level (0..100) for PC Dashboard live mic meter
"""

import asyncio
import io
import math
import struct
import time

try:
    from PIL import Image
    import numpy as np
    HAS_IMG = True
except ImportError:
    HAS_IMG = False

try:
    import pyvirtualcam
    HAS_VCAM = True
except ImportError:
    HAS_VCAM = False

try:
    import sounddevice as sd
    HAS_AUDIO_OUT = True
except ImportError:
    HAS_AUDIO_OUT = False


class SyncoraAVBridge:
    def __init__(self):
        self.latest_jpeg: bytes = b""
        self.cam_active: bool = False
        self.mic_active: bool = False
        self.cam_fps: float = 0.0
        self.mic_level: int = 0  # 0..100 VU meter
        self.frame_count: int = 0
        self.last_frame_ts: float = 0.0
        self.last_mic_ts: float = 0.0
        self._frame_event = asyncio.Event()
        self._vcam = None
        self._vcam_size = (0, 0)
        self._audio_stream = None
        self._vcam_device_name = ""
        self._vmic_device_name = ""

    def get_status(self) -> dict:
        now = time.time()
        cam_live = self.cam_active and (now - self.last_frame_ts < 4.0)
        mic_live = self.mic_active and (now - self.last_mic_ts < 4.0)
        return {
            "cam_live": cam_live,
            "mic_live": mic_live,
            "cam_fps": round(self.cam_fps, 1) if cam_live else 0.0,
            "mic_level": self.mic_level if mic_live else 0,
            "frame_count": self.frame_count,
            "virtual_cam_ready": HAS_VCAM and HAS_IMG,
            "virtual_mic_ready": HAS_AUDIO_OUT and HAS_IMG,
            "virtual_cam_device": self._vcam_device_name,
            "virtual_mic_device": self._vmic_device_name,
        }

    def _ensure_vcam(self, width: int, height: int):
        if not (HAS_VCAM and HAS_IMG):
            return
        if self._vcam is not None and self._vcam_size == (width, height):
            return
        try:
            if self._vcam is not None:
                self._vcam.close()
            self._vcam = pyvirtualcam.Camera(width=width, height=height, fps=24)
            self._vcam_size = (width, height)
            self._vcam_device_name = self._vcam.device
        except Exception:
            self._vcam = None

    def push_camera_frame(self, jpeg_bytes: bytes):
        if not jpeg_bytes:
            return
        now = time.time()
        if self.last_frame_ts > 0:
            dt = max(0.01, now - self.last_frame_ts)
            self.cam_fps = 0.8 * self.cam_fps + 0.2 * (1.0 / dt)
        self.last_frame_ts = now
        self.cam_active = True
        self.latest_jpeg = jpeg_bytes
        self.frame_count += 1
        self._frame_event.set()
        self._frame_event.clear()

        # Feed Windows Virtual Webcam if pyvirtualcam is available
        if HAS_VCAM and HAS_IMG:
            try:
                img = Image.open(io.BytesIO(jpeg_bytes)).convert("RGB")
                w, h = img.size
                self._ensure_vcam(w, h)
                if self._vcam is not None:
                    self._vcam.send(np.asarray(img))
            except Exception:
                pass

    def _ensure_audio_stream(self, sample_rate: int = 16000):
        if not (HAS_AUDIO_OUT and HAS_IMG):
            return
        if self._audio_stream is not None:
            return
        try:
            # Prefer VB-Audio Virtual Cable ("CABLE Input") so apps see it as a Virtual Mic
            target_dev = None
            for idx, dev in enumerate(sd.query_devices()):
                name = str(dev.get("name", ""))
                if dev.get("max_output_channels", 0) > 0 and "cable input" in name.lower():
                    target_dev = idx
                    self._vmic_device_name = name
                    break
            self._audio_stream = sd.RawOutputStream(
                samplerate=sample_rate,
                channels=1,
                dtype="int16",
                device=target_dev,
            )
            self._audio_stream.start()
            if not self._vmic_device_name:
                self._vmic_device_name = "Default Audio Output (Install VB-Cable for Virtual Mic)"
        except Exception:
            self._audio_stream = None

    def push_mic_pcm(self, pcm16_bytes: bytes, sample_rate: int = 16000) -> int:
        """Accept 16-bit signed little-endian mono PCM audio and route to Virtual Mic."""
        if not pcm16_bytes or len(pcm16_bytes) < 2:
            return 0
        self.last_mic_ts = time.time()
        self.mic_active = True

        # Compute RMS VU meter (0..100) using pure Python stdlib
        n_samples = len(pcm16_bytes) // 2
        samples = struct.unpack(f"<{n_samples}h", pcm16_bytes[:n_samples * 2])
        sq_sum = sum(s * s for s in samples)
        rms = math.sqrt(sq_sum / max(1, n_samples))
        self.mic_level = min(100, int((rms / 12000.0) * 100))

        if HAS_AUDIO_OUT and HAS_IMG:
            self._ensure_audio_stream(sample_rate)
            if self._audio_stream is not None:
                try:
                    self._audio_stream.write(pcm16_bytes)
                except Exception:
                    pass
        return self.mic_level

    def stop_camera(self):
        self.cam_active = False
        self.cam_fps = 0.0
        if self._vcam is not None:
            try:
                self._vcam.close()
            except Exception:
                pass
            self._vcam = None

    def stop_mic(self):
        self.mic_active = False
        self.mic_level = 0
        if self._audio_stream is not None:
            try:
                self._audio_stream.stop()
                self._audio_stream.close()
            except Exception:
                pass
            self._audio_stream = None

    async def wait_next_frame(self, timeout: float = 2.0) -> bytes:
        try:
            await asyncio.wait_for(self._frame_event.wait(), timeout=timeout)
        except asyncio.TimeoutError:
            pass
        return self.latest_jpeg
