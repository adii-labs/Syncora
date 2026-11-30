package com.syncora.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Syncora v1.0.0 — Native Android Camera2 & Microphone Streamer
 * Streams real JPEG camera frames and 16kHz mono PCM16 audio directly to the
 * Syncora PC Server over local LAN HTTP (zero WebView HTTPS restriction).
 */
class CameraMicStreamer(
    private val pcBaseUrl: String,
    private val token: String
) {
    private val micRunning = AtomicBoolean(false)
    private var micThread: Thread? = null

    private val camRunning = AtomicBoolean(false)
    private var camDevice: CameraDevice? = null
    private var camSession: CameraCaptureSession? = null
    private var camReader: ImageReader? = null
    private var camThread: HandlerThread? = null
    @Volatile private var lastCamPushMs = 0L

    @SuppressLint("MissingPermission")
    fun startMicStream() {
        if (micRunning.getAndSet(true)) return
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        micThread = Thread {
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            val chunk = ByteArray(3200)
            try {
                recorder.startRecording()
                while (micRunning.get()) {
                    val n = recorder.read(chunk, 0, chunk.size)
                    if (n > 0) {
                        postRaw("$pcBaseUrl/api/av/mic?token=$token&sr=$sampleRate", chunk, n)
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { recorder.stop(); recorder.release() } catch (_: Exception) {}
            }
        }.apply { start() }
    }

    fun stopMicStream() {
        micRunning.set(false)
        micThread?.interrupt()
        micThread = null
    }

    @SuppressLint("MissingPermission")
    fun startCameraStream(context: Context) {
        if (camRunning.getAndSet(true)) return
        try {
            val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            var chosenId: String? = null
            for (id in mgr.cameraIdList) {
                val chars = mgr.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    chosenId = id
                    break
                }
            }
            if (chosenId == null) chosenId = mgr.cameraIdList.firstOrNull()
            if (chosenId == null) { camRunning.set(false); return }

            camThread = HandlerThread("SyncoraCamThread").apply { start() }
            val handler = Handler(camThread!!.looper)

            camReader = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val now = System.currentTimeMillis()
                        if (camRunning.get() && now - lastCamPushMs >= 100L) {
                            lastCamPushMs = now
                            val buf = img.planes[0].buffer
                            val bytes = ByteArray(buf.remaining())
                            buf.get(bytes)
                            pushCameraJpeg(bytes)
                        }
                    } catch (_: Exception) {
                    } finally {
                        img.close()
                    }
                }, handler)
            }

            mgr.openCamera(chosenId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!camRunning.get()) { camera.close(); return }
                    camDevice = camera
                    try {
                        val surface = camReader!!.surface
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                if (!camRunning.get()) { session.close(); return }
                                camSession = session
                                try {
                                    val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(surface)
                                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                        set(CaptureRequest.JPEG_QUALITY, 68.toByte())
                                    }
                                    session.setRepeatingRequest(req.build(), null, handler)
                                } catch (_: Exception) {}
                            }
                            override fun onConfigureFailed(session: CameraCaptureSession) {}
                        }, handler)
                    } catch (_: Exception) {}
                }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); stopCameraStream() }
                override fun onError(camera: CameraDevice, error: Int) { camera.close(); stopCameraStream() }
            }, handler)
        } catch (_: Exception) {
            stopCameraStream()
        }
    }

    fun stopCameraStream() {
        camRunning.set(false)
        try { camSession?.close() } catch (_: Exception) {}
        try { camDevice?.close() } catch (_: Exception) {}
        try { camReader?.close() } catch (_: Exception) {}
        try { camThread?.quitSafely() } catch (_: Exception) {}
        camSession = null; camDevice = null; camReader = null; camThread = null
    }

    fun stopAll() {
        stopCameraStream()
        stopMicStream()
    }

    fun pushCameraJpeg(jpegBytes: ByteArray) {
        postRaw("$pcBaseUrl/api/av/frame?token=$token", jpegBytes, jpegBytes.size)
    }

    private fun postRaw(endpoint: String, data: ByteArray, length: Int) {
        try {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 1500
                readTimeout = 1500
                setRequestProperty("Content-Type", "application/octet-stream")
                setFixedLengthStreamingMode(length)
            }
            conn.outputStream.use { os: OutputStream -> os.write(data, 0, length) }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {}
    }
}
