"""
Syncora v1.0.0 — Virtual Webcam, Silent Virtual Mic & Test/Record Audio Bridge
- NEVER plays Phone Mic out loud on PC speakers by default!
- Routes Phone Mic silently ONLY into VB-Audio Virtual Cable ("CABLE Input") so Windows apps see it as a Mic.
- Optional Dashboard "Test Mic (Listen)" toggle lets the user hear their mic on PC speakers on demand.
- Built-in WAV Mic Recorder (Start / Stop & Download) right from PC Dashboard.
- Automatically feeds Phone Camera JPEG frames into OBS Virtual Camera (via pyvirtualcam) when installed.
"""

import asyncio
import io
import math
import mmap
import sys
import struct
import time
import wave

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
        self.latest_front_jpeg: bytes = b""
        self.latest_back_jpeg: bytes = b""
        self.last_front_ts: float = 0.0
        self.last_back_ts: float = 0.0
        self.cam_active: bool = False
        self.cam_facing: str = "front"
        self.mic_active: bool = False
        self.mic_monitor: bool = False  # OFF by default! Never echo to speakers unless user clicks Test Mic!
        self.mic_recording: bool = False
        self._rec_chunks: list[bytes] = []
        self._rec_sr: int = 16000
        self.last_wav: bytes = b""

        self.cam_fps: float = 0.0
        self.mic_level: int = 0
        self.frame_count: int = 0
        self.last_frame_ts: float = 0.0
        self.last_mic_ts: float = 0.0
        self._frame_event = asyncio.Event()

        self._vcam = None
        self._vcam_size = (0, 0)
        self._vmic_stream = None
        self._mon_stream = None
        self._vcam_device_name = "Syncora Native Virtual Cam (Shared Memory)"
        self._shm_front = None
        self._shm_back = None
        self._shm_seq_f = 0
        self._shm_seq_b = 0
        self._vmic_device_name = ""
        self._detect_drivers()

    def _detect_drivers(self):
        if HAS_AUDIO_OUT:
            try:
                for dev in sd.query_devices():
                    nm = str(dev.get("name", ""))
                    if dev.get("max_output_channels", 0) > 0 and "cable input" in nm.lower():
                        self._vmic_device_name = nm
                        break
            except Exception:
                pass

    def get_status(self) -> dict:
        now = time.time()
        cam_live = self.cam_active and (now - self.last_frame_ts < 4.0)
        mic_live = self.mic_active and (now - self.last_mic_ts < 4.0)
        return {
            "cam_live": cam_live,
            "cam_active": cam_live,
            "cam_facing": self.cam_facing,
            "front_live": (now - self.last_front_ts < 4.0) and bool(self.latest_front_jpeg),
            "back_live": (now - self.last_back_ts < 4.0) and bool(self.latest_back_jpeg),
            "mic_live": mic_live,
            "mic_active": mic_live,
            "mic_monitor": self.mic_monitor,
            "mic_recording": self.mic_recording,
            "has_recording": bool(self.last_wav),
            "cam_fps": round(self.cam_fps, 1) if cam_live else 0.0,
            "mic_level": self.mic_level if mic_live else 0,
            "frame_count": self.frame_count,
            "vcam_ready": bool(self._vcam is not None or (HAS_VCAM and HAS_IMG)),
            "vmic_ready": bool(self._vmic_device_name),
            "virtual_cam_device": self._vcam_device_name,
            "virtual_mic_device": self._vmic_device_name,
        }

    def set_mic_monitor(self, enabled: bool):
        self.mic_monitor = bool(enabled)
        if not self.mic_monitor and self._mon_stream is not None:
            try:
                self._mon_stream.stop(); self._mon_stream.close()
            except Exception:
                pass
            self._mon_stream = None

    def start_mic_record(self):
        self._rec_chunks = []
        self.mic_recording = True

    def stop_mic_record(self) -> bytes:
        self.mic_recording = False
        raw = b"".join(self._rec_chunks)
        self._rec_chunks = []
        if not raw:
            return b""
        buf = io.BytesIO()
        with wave.open(buf, "wb") as wf:
            wf.setnchannels(1)
            wf.setsampwidth(2)
            wf.setframerate(self._rec_sr)
            wf.writeframes(raw)
        self.last_wav = buf.getvalue()
        return self.last_wav

    def _write_shm_frame(self, jpeg_bytes: bytes, is_back: bool = False):
        """Write 640x480 bottom-up BGR24 frame into Windows Shared Memory for SyncoraVirtualCam.dll."""
        try:
            W, H = 640, 480
            total = 16 + W * H * 3
            tag = "Local\\SyncoraCamBack" if is_back else "Local\\SyncoraCamFront"
            shm = self._shm_back if is_back else self._shm_front
            if shm is None:
                shm = mmap.mmap(-1, total, tagname=tag, access=mmap.ACCESS_WRITE)
                if is_back: self._shm_back = shm
                else: self._shm_front = shm
            img = Image.open(io.BytesIO(jpeg_bytes)).convert("RGB").resize((W, H), Image.BILINEAR)
            arr = np.asarray(img)[::-1, :, ::-1]  # flip vertically (bottom-up) & RGB->BGR24
            if is_back:
                self._shm_seq_b += 1
                seq = self._shm_seq_b
            else:
                self._shm_seq_f += 1
                seq = self._shm_seq_f
            hdr = struct.pack("<IIII", 0x53594E43, W, H, seq)
            shm.seek(0)
            shm.write(hdr)
            shm.write(arr.tobytes())
        except Exception:
            pass

    def _ensure_vcam(self, width: int, height: int):
        if not (HAS_VCAM and HAS_IMG):
            return
        if self._vcam is not None and self._vcam_size == (width, height):
            return
        try:
            if self._vcam is not None:
                self._vcam.close()
            self._vcam = pyvirtualcam.Camera(width=width, height=height, fps=20)
            self._vcam_size = (width, height)
            self._vcam_device_name = self._vcam.device
        except Exception:
            self._vcam = None

    def push_camera_frame(self, jpeg_bytes: bytes, facing: str = ""):
        if not jpeg_bytes:
            return
        if facing in ("front", "back"):
            self.cam_facing = facing
        now = time.time()
        if self.last_frame_ts > 0:
            dt = max(0.01, now - self.last_frame_ts)
            self.cam_fps = 0.8 * self.cam_fps + 0.2 * (1.0 / dt)
        self.last_frame_ts = now
        self.cam_active = True
        self.latest_jpeg = jpeg_bytes
        if self.cam_facing == "back":
            self.latest_back_jpeg = jpeg_bytes
            self.last_back_ts = now
        else:
            self.latest_front_jpeg = jpeg_bytes
            self.last_front_ts = now
        self.frame_count += 1
        self._frame_event.set()
        self._frame_event.clear()

        # Feed Native C++ SyncoraVirtualCam.dll via Windows Shared Memory (ZERO OBS needed!)
        if HAS_IMG and sys.platform == "win32":
            self._write_shm_frame(jpeg_bytes, is_back=(self.cam_facing == "back"))
        # Also feed pyvirtualcam if installed
        if HAS_VCAM and HAS_IMG:
            try:
                img = Image.open(io.BytesIO(jpeg_bytes)).convert("RGB")
                w, h = img.size
                self._ensure_vcam(w, h)
                if self._vcam is not None:
                    self._vcam.send(np.asarray(img))
            except Exception:
                pass

    def _ensure_vmic_stream(self, sample_rate: int = 16000):
        """ONLY open VB-Audio Virtual Cable ('CABLE Input') — NEVER default PC speakers!"""
        if not HAS_AUDIO_OUT or self._vmic_stream is not None:
            return
        try:
            target_dev = None
            for idx, dev in enumerate(sd.query_devices()):
                name = str(dev.get("name", ""))
                if dev.get("max_output_channels", 0) > 0 and "cable input" in name.lower():
                    target_dev = idx
                    self._vmic_device_name = name
                    break
            if target_dev is None:
                return  # Do NOT fall back to PC speakers!
            self._vmic_stream = sd.RawOutputStream(
                samplerate=sample_rate, channels=1, dtype="int16", device=target_dev
            )
            self._vmic_stream.start()
        except Exception:
            self._vmic_stream = None

    def _ensure_monitor_stream(self, sample_rate: int = 16000):
        """Play to PC speakers ONLY when user clicks Test Mic (Listen) on Dashboard."""
        if not HAS_AUDIO_OUT or not self.mic_monitor or self._mon_stream is not None:
            return
        try:
            self._mon_stream = sd.RawOutputStream(samplerate=sample_rate, channels=1, dtype="int16")
            self._mon_stream.start()
        except Exception:
            self._mon_stream = None

    def push_mic_pcm(self, pcm16_bytes: bytes, sample_rate: int = 16000) -> int:
        if not pcm16_bytes or len(pcm16_bytes) < 2:
            return 0
        self.last_mic_ts = time.time()
        self.mic_active = True
        self._rec_sr = sample_rate

        n_samples = len(pcm16_bytes) // 2
        samples = struct.unpack(f"<{n_samples}h", pcm16_bytes[:n_samples * 2])
        rms = math.sqrt(sum(s * s for s in samples) / max(1, n_samples))
        self.mic_level = min(100, int((rms / 12000.0) * 100))

        if self.mic_recording:
            self._rec_chunks.append(pcm16_bytes)

        # Silent Virtual Mic (VB-Cable) routing
        if HAS_AUDIO_OUT:
            self._ensure_vmic_stream(sample_rate)
            if self._vmic_stream is not None:
                try:
                    self._vmic_stream.write(pcm16_bytes)
                except Exception:
                    pass
            # Optional speaker monitor ONLY if Test Mic is ON
            if self.mic_monitor:
                self._ensure_monitor_stream(sample_rate)
                if self._mon_stream is not None:
                    try:
                        self._mon_stream.write(pcm16_bytes)
                    except Exception:
                        pass
        return self.mic_level

    def stop_camera(self, facing: str = "all"):
        f_low = (facing or "all").lower()
        if f_low == "front":
            self.last_front_ts = 0.0
            self.latest_front_jpeg = b""
            if time.time() - self.last_back_ts >= 4.0:
                self.cam_active = False
            return
        if f_low == "back":
            self.last_back_ts = 0.0
            self.latest_back_jpeg = b""
            if time.time() - self.last_front_ts >= 4.0:
                self.cam_active = False
            return
        self.cam_active = False
        self.last_front_ts = 0.0
        self.last_back_ts = 0.0
        self.latest_front_jpeg = b""
        self.latest_back_jpeg = b""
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
        self.set_mic_monitor(False)
        if self._vmic_stream is not None:
            try:
                self._vmic_stream.stop(); self._vmic_stream.close()
            except Exception:
                pass
            self._vmic_stream = None

    async def wait_next_frame(self, timeout: float = 2.0) -> bytes:
        try:
            await asyncio.wait_for(self._frame_event.wait(), timeout=timeout)
        except asyncio.TimeoutError:
            pass
        return self.latest_jpeg
