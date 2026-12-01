package com.syncora.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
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
import android.view.OrientationEventListener
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Syncora v1.0.0 — Native Android Camera2 (Upright Rotation + Front/Back Switch) & Mic Streamer
 * Automatically rotates raw sensor frames using SENSOR_ORIENTATION so video is always 0-deg upright!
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
    @Volatile var currentFacing: String = "front"
    @Volatile private var deviceRotationDeg: Int = 0
    private var orientListener: OrientationEventListener? = null
        private set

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

    fun switchCamera(context: Context, facing: String) {
        val target = if (facing.lowercase() == "back") "back" else "front"
        currentFacing = target
        if (camRunning.get()) {
            stopCameraStream()
            startCameraStream(context, target)
        }
    }

    @SuppressLint("MissingPermission")
    fun startCameraStream(context: Context, facing: String = currentFacing) {
        if (camRunning.getAndSet(true)) return
        currentFacing = if (facing.lowercase() == "back") "back" else "front"
        try {
            val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val wantLens = if (currentFacing == "back") CameraCharacteristics.LENS_FACING_BACK else CameraCharacteristics.LENS_FACING_FRONT
            var chosenId: String? = null
            var sensorOrientation = 90
            for (id in mgr.cameraIdList) {
                val chars = mgr.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) == wantLens) {
                    chosenId = id
                    sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                    break
                }
            }
            if (chosenId == null) {
                chosenId = mgr.cameraIdList.firstOrNull()
                if (chosenId != null) {
                    sensorOrientation = mgr.getCameraCharacteristics(chosenId).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                }
            }
            if (chosenId == null) { camRunning.set(false); return }

            val sensorRot = sensorOrientation
            val isFront = (currentFacing == "front")
            try {
                orientListener?.disable()
                orientListener = object : OrientationEventListener(context.applicationContext) {
                    override fun onOrientationChanged(orientation: Int) {
                        if (orientation == ORIENTATION_UNKNOWN) return
                        deviceRotationDeg = (((orientation + 45) / 90) * 90) % 360
                    }
                }.apply { enable() }
            } catch (_: Exception) {}

            camThread = HandlerThread("SyncoraCamThread").apply { start() }
            val handler = Handler(camThread!!.looper)

            camReader = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val now = System.currentTimeMillis()
                        if (camRunning.get() && now - lastCamPushMs >= 95L) {
                            lastCamPushMs = now
                            val buf = img.planes[0].buffer
                            val rawBytes = ByteArray(buf.remaining())
                            buf.get(rawBytes)
                            val dynamicRot = if (isFront) (sensorRot - deviceRotationDeg + 360) % 360 else (sensorRot + deviceRotationDeg) % 360
                            val upright = rotateJpegUpright(rawBytes, dynamicRot, isFront)
                            pushCameraJpeg(upright)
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
                                        set(CaptureRequest.JPEG_QUALITY, 70.toByte())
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

    private fun rotateJpegUpright(jpegBytes: ByteArray, rotDeg: Int, mirrorX: Boolean): ByteArray {
        if (rotDeg == 0 && !mirrorX) return jpegBytes
        val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return jpegBytes
        return try {
            val m = Matrix()
            if (rotDeg != 0) m.postRotate(rotDeg.toFloat())
            if (mirrorX) m.postScale(-1f, 1f)
            val outBmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            val baos = ByteArrayOutputStream()
            outBmp.compress(Bitmap.CompressFormat.JPEG, 72, baos)
            if (outBmp !== bmp) outBmp.recycle()
            bmp.recycle()
            baos.toByteArray()
        } catch (_: Exception) {
            bmp.recycle()
            jpegBytes
        }
    }

    fun stopCameraStream() {
        camRunning.set(false)
        try { orientListener?.disable() } catch (_: Exception) {}; orientListener = null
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
        postRaw("$pcBaseUrl/api/av/frame?token=$token&facing=$currentFacing", jpegBytes, jpegBytes.size)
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
