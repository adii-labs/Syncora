package com.syncora.app

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Syncora v1.0.0 (Phase 5) — Live Phone Screen Capture (MediaProjection)
 * Captures the Android screen, compresses to lightweight JPEG, and pushes
 * frames to the Syncora PC Server (/api/phone-mirror/frame) so the Phone
 * screen mirrors live inside the PC Dashboard for mouse/keyboard control.
 */
class PhoneScreenCapture(
    private val projection: MediaProjection,
    private val pcBaseUrl: String,
    private val token: String,
    private val width: Int = 480,
    private val height: Int = 854,
    private val densityDpi: Int = 160
) {
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private val running = AtomicBoolean(false)
    @Volatile private var lastPushMs = 0L

    fun start(maxFps: Int = 12) {
        if (running.getAndSet(true)) return
        val minIntervalMs = 1000L / maxFps.coerceIn(2, 24)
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
                        width + rowPadding / pixelStride,
                        height,
                        Bitmap.Config.ARGB_8888
                    )
                    bmp.copyPixelsFromBuffer(plane.buffer)
                    val cropped = Bitmap.createBitmap(bmp, 0, 0, width, height)
                    val baos = ByteArrayOutputStream()
                    cropped.compress(Bitmap.CompressFormat.JPEG, 52, baos)
                    bmp.recycle()
                    cropped.recycle()
                    pushFrame(baos.toByteArray())
                } catch (_: Exception) {
                } finally {
                    image.close()
                }
            }, handler)
        }

        virtualDisplay = projection.createVirtualDisplay(
            "SyncoraPhoneMirror",
            width, height, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null, handler
        )
    }

    fun stop() {
        running.set(false)
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { handlerThread?.quitSafely() } catch (_: Exception) {}
    }

    private fun pushFrame(jpeg: ByteArray) {
        try {
            val conn = (URL("$pcBaseUrl/api/phone-mirror/frame?token=$token").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 1500
                readTimeout = 1500
                setRequestProperty("Content-Type", "image/jpeg")
                setRequestProperty("Connection", "Keep-Alive")
                setFixedLengthStreamingMode(jpeg.size)
            }
            conn.outputStream.use { os: OutputStream -> os.write(jpeg) }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {}
    }
}
