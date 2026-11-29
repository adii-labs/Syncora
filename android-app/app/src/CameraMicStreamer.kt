package com.syncora.app

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Base64
import org.json.JSONObject
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Syncora Phase 4 — Native Android Microphone & Camera Frame Streamer
 * Streams 16kHz mono PCM16 audio chunks and JPEG camera frames directly
 * to Syncora PC Server over local LAN (works over plain HTTP without HTTPS).
 */
class CameraMicStreamer(
    private val pcBaseUrl: String,
    private val token: String
) {
    private val micRunning = AtomicBoolean(false)
    private var micThread: Thread? = null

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
            val chunk = ByteArray(3200) // ~100ms chunks at 16kHz 16-bit mono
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
                try {
                    recorder.stop()
                    recorder.release()
                } catch (_: Exception) {}
            }
        }.apply { start() }
    }

    fun stopMicStream() {
        micRunning.set(false)
        micThread?.interrupt()
        micThread = null
    }

    /** Push a single JPEG camera frame (from Camera2 ImageReader) to Syncora PC Server. */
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
            conn.outputStream.use { os: OutputStream ->
                os.write(data, 0, length)
            }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {
        }
    }
}
