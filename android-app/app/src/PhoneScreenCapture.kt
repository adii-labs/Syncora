package com.syncora.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Syncora v1.0.0 — Display & Audio-Only Phone Screen Mirror (MediaProjection)
 * High-quality 720x1280 JPEG frames + internal Android 10+ media audio capture.
 */
class PhoneScreenCapture(
    private val projection: MediaProjection,
    private val pcBaseUrl: String,
    private val token: String,
    private var width: Int = 720,
    private var height: Int = 1280,
    private val densityDpi: Int = 200
) {
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var audioThread: Thread? = null
    private val running = AtomicBoolean(false)
    @Volatile private var lastPushMs = 0L

    fun start(maxFps: Int = 18, captureAudio: Boolean = true) {
        if (running.getAndSet(true)) return
        val dm = android.content.res.Resources.getSystem().displayMetrics
        if (dm.widthPixels > dm.heightPixels) { width = 1280; height = 720 } else { width = 720; height = 1280 }
        val minIntervalMs = 1000L / maxFps.coerceIn(4, 24)
        handlerThread = HandlerThread("SyncoraMirrorThread").apply { start() }
        val handler = Handler(handlerThread!!.looper)

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val now = System.currentTimeMillis()
                    if (!running.get() || now - lastPushMs < minIntervalMs) return@setOnImageAvailableListener
                    lastPushMs = now

                    val plane = image.planes[0]
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * width
                    val bmp = Bitmap.createBitmap(
                        width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888
                    )
                    bmp.copyPixelsFromBuffer(plane.buffer)
                    val cropped = Bitmap.createBitmap(bmp, 0, 0, width, height)
                    val baos = ByteArrayOutputStream()
                    cropped.compress(Bitmap.CompressFormat.JPEG, 66, baos)
                    bmp.recycle()
                    cropped.recycle()
                    pushRaw("$pcBaseUrl/api/phone-mirror/frame?token=$token", "image/jpeg", baos.toByteArray(), baos.size())
                } catch (_: Exception) {
                } finally {
                    image.close()
                }
            }, handler)
        }

        virtualDisplay = projection.createVirtualDisplay(
            "SyncoraPhoneMirror", width, height, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, handler
        )

        if (captureAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startInternalAudio()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startInternalAudio() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (android.content.pm.PackageManager.PERMISSION_GRANTED != android.os.Process.myPid().let { 0 }) { /* guarded below */ }
        val sr = 22050
        audioThread = Thread {
            var recorder: AudioRecord? = null
            try {
                val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sr)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
                val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(2646)
                recorder = AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(minBuf * 2)
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build()
                val chunk = ByteArray(2646) // ~60ms low-latency audio chunk
                recorder.startRecording()
                while (running.get()) {
                    val n = recorder.read(chunk, 0, chunk.size)
                    if (n > 0) {
                        pushRaw("$pcBaseUrl/api/phone-mirror/audio?token=$token&sr=$sr", "application/octet-stream", chunk, n)
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { recorder?.stop(); recorder?.release() } catch (_: Exception) {}
            }
        }.apply { start() }
    }

    fun stop() {
        running.set(false)
        try { audioThread?.interrupt() } catch (_: Exception) {}
        audioThread = null
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { handlerThread?.quitSafely() } catch (_: Exception) {}
    }

    private fun pushRaw(url: String, ctype: String, data: ByteArray, length: Int) {
        try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 1500
                readTimeout = 1500
                setRequestProperty("Content-Type", ctype)
                setRequestProperty("Connection", "Keep-Alive")
                setFixedLengthStreamingMode(length)
            }
            conn.outputStream.use { os: OutputStream -> os.write(data, 0, length) }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {}
    }
}
