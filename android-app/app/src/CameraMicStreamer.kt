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
 * Syncora v1.0.0 — Independent Simultaneous Dual Camera2 (Front + Back) & Mic Streamer
 * - Can stream Front only, Back only, or BOTH simultaneously on concurrent-camera phones.
 * - Uses OrientationEventListener so both streams stay 0-deg upright at 0/90/180/270 deg.
 */
class CameraMicStreamer(
    private val pcBaseUrl: String,
    private val token: String,
    private val onCamNotice: ((String) -> Unit)? = null
) {
    private val micRunning = AtomicBoolean(false)
    private var micThread: Thread? = null

    @Volatile private var deviceRotationDeg: Int = 0
    private var orientListener: OrientationEventListener? = null

    private inner class LensStream(val facing: String) {
        val running = AtomicBoolean(false)
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null
        var thread: HandlerThread? = null
        @Volatile var lastPushMs = 0L

        @SuppressLint("MissingPermission")
        fun start(context: Context) {
            if (running.getAndSet(true)) return
            ensureOrientationListener(context)
            try {
                val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val wantLens = if (facing == "back") CameraCharacteristics.LENS_FACING_BACK else CameraCharacteristics.LENS_FACING_FRONT
                var chosenId: String? = null
                var sensorRot = 90
                for (id in mgr.cameraIdList) {
                    val chars = mgr.getCameraCharacteristics(id)
                    if (chars.get(CameraCharacteristics.LENS_FACING) == wantLens) {
                        chosenId = id
                        sensorRot = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                        break
                    }
                }
                if (chosenId == null) {
                    running.set(false)
                    onCamNotice?.invoke("${facing.uppercase()} camera not found")
                    return
                }

                val isFront = (facing == "front")
                val sRot = sensorRot
                thread = HandlerThread("SyncoraCam_$facing").apply { start() }
                val handler = Handler(thread!!.looper)

                reader = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 2).apply {
                    setOnImageAvailableListener({ rdr ->
                        val img = rdr.acquireLatestImage() ?: return@setOnImageAvailableListener
                        try {
                            val now = System.currentTimeMillis()
                            if (running.get() && now - lastPushMs >= 95L) {
                                lastPushMs = now
                                val buf = img.planes[0].buffer
                                val raw = ByteArray(buf.remaining())
                                buf.get(raw)
                                val dynRot = if (isFront) (sRot - deviceRotationDeg + 360) % 360 else (sRot + deviceRotationDeg) % 360
                                val upright = rotateJpegUpright(raw, dynRot, isFront)
                                postRaw("$pcBaseUrl/api/av/frame?token=$token&facing=$facing", upright, upright.size)
                            }
                        } catch (_: Exception) {
                        } finally {
                            img.close()
                        }
                    }, handler)
                }

                mgr.openCamera(chosenId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (!running.get()) { camera.close(); return }
                        device = camera
                        try {
                            val surface = reader!!.surface
                            @Suppress("DEPRECATION")
                            camera.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(sess: CameraCaptureSession) {
                                    if (!running.get()) { sess.close(); return }
                                    session = sess
                                    try {
                                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                            addTarget(surface)
                                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                            set(CaptureRequest.JPEG_QUALITY, 72.toByte())
                                        }
                                        sess.setRepeatingRequest(req.build(), null, handler)
                                    } catch (_: Exception) {}
                                }
                                override fun onConfigureFailed(sess: CameraCaptureSession) {}
                            }, handler)
                        } catch (_: Exception) {}
                    }
                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close(); stop()
                    }
                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close(); stop()
                        if (error == ERROR_MAX_CAMERAS_IN_USE || error == ERROR_CAMERA_IN_USE) {
                            onCamNotice?.invoke("Phone hardware allows 1 camera at a time — turn off the other lens first")
                        }
                    }
                }, handler)
            } catch (_: Exception) {
                stop()
            }
        }

        fun stop() {
            running.set(false)
            try { session?.close() } catch (_: Exception) {}
            try { device?.close() } catch (_: Exception) {}
            try { reader?.close() } catch (_: Exception) {}
            try { thread?.quitSafely() } catch (_: Exception) {}
            session = null; device = null; reader = null; thread = null
            maybeStopOrientationListener()
        }
    }

    private val frontLens = LensStream("front")
    private val backLens = LensStream("back")

    private fun ensureOrientationListener(context: Context) {
        if (orientListener != null) return
        try {
            orientListener = object : OrientationEventListener(context.applicationContext) {
                override fun onOrientationChanged(orientation: Int) {
                    if (orientation == ORIENTATION_UNKNOWN) return
                    deviceRotationDeg = (((orientation + 45) / 90) * 90) % 360
                }
            }.apply { enable() }
        } catch (_: Exception) {}
    }

    private fun maybeStopOrientationListener() {
        if (!frontLens.running.get() && !backLens.running.get()) {
            try { orientListener?.disable() } catch (_: Exception) {}
            orientListener = null
        }
    }

    fun isAnyCameraRunning(): Boolean = frontLens.running.get() || backLens.running.get()

    fun startCameraStream(context: Context, facing: String = "front") {
        when (facing.lowercase()) {
            "back" -> backLens.start(context)
            "both" -> {
                frontLens.start(context)
                backLens.start(context)
            }
            else -> frontLens.start(context)
        }
    }

    fun stopCameraStream(facing: String = "both") {
        when (facing.lowercase()) {
            "front" -> frontLens.stop()
            "back" -> backLens.stop()
            else -> {
                frontLens.stop()
                backLens.stop()
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startMicStream() {
        if (micRunning.getAndSet(true)) return
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        micThread = Thread {
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2
            )
            val chunk = ByteArray(3200)
            try {
                recorder.startRecording()
                while (micRunning.get()) {
                    val n = recorder.read(chunk, 0, chunk.size)
                    if (n > 0) postRaw("$pcBaseUrl/api/av/mic?token=$token&sr=$sampleRate", chunk, n)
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

    fun stopAll() {
        stopCameraStream("both")
        stopMicStream()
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

    private fun postRaw(endpoint: String, data: ByteArray, length: Int) {
        try {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 1500
                readTimeout = 1500
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("Connection", "Keep-Alive")
                setFixedLengthStreamingMode(length)
            }
            conn.outputStream.use { os: OutputStream -> os.write(data, 0, length) }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {}
    }
}
