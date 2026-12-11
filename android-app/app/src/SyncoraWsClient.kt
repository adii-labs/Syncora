package com.syncora.app

import android.os.Build
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Native OkHttp WebSocket client for Syncora v2.1.
 * Handles Control WS (JSON) and dedicated on-demand Screen Binary WS (raw JPEG frames).
 */
class SyncoraWsClient(
    private val baseUrl: String,
    private val token: String,
    private val onStatusChanged: (connected: Boolean, pcName: String) -> Unit,
    private val onClipboardFromPc: (text: String) -> Unit,
    private val onFileSettingsChanged: () -> Unit,
    private val onScreenFrame: (jpeg: ByteArray) -> Unit
) {
    private val http = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var controlWs: WebSocket? = null
    @Volatile private var screenWs: WebSocket? = null
    @Volatile var isConnected: Boolean = false
        private set

    private fun wsBase(): String = baseUrl.replaceFirst("http://", "ws://").replaceFirst("https://", "wss://")

    fun connectControl(batteryPct: Int = -1, charging: Boolean = false) {
        disconnectControl()
        val devName = URLEncoder.encode(Build.MODEL ?: "Android", "UTF-8")
        val url = "${wsBase()}/ws?role=control&token=${URLEncoder.encode(token, "UTF-8")}&name=$devName"
        val req = Request.Builder().url(url).build()
        controlWs = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isConnected = true
                val hello = JSONObject().apply {
                    put("type", "hello")
                    put("name", Build.MODEL ?: "Android")
                    put("battery", batteryPct)
                    put("charging", charging)
                    put("conn_mode", if (baseUrl.contains("127.0.0.1")) "usb" else "wifi")
                    if (SyncoraBridgeService.serverUrl.isNotBlank()) {
                        put("phone_server_url", SyncoraBridgeService.serverUrl)
                        put("phone_server_token", SyncoraBridgeService.currentToken)
                    }
                }
                webSocket.send(hello.toString())
                onStatusChanged(true, "")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = JSONObject(text)
                    when (obj.optString("type")) {
                        "welcome" -> onStatusChanged(true, obj.optString("pc_name", ""))
                        "clipboard_update" -> {
                            val t = obj.optString("text", "")
                            if (t.isNotEmpty()) onClipboardFromPc(t)
                        }
                        "file_settings_changed" -> onFileSettingsChanged()
                    }
                } catch (_: Exception) {}
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isConnected = false
                onStatusChanged(false, "")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isConnected = false
                onStatusChanged(false, "")
            }
        })
    }

    fun startScreenStream(monitorIndex: Int = 1, maxW: Int = 1280, quality: Int = 65) {
        stopScreenStream()
        val url = "${wsBase()}/ws?role=screen&token=${URLEncoder.encode(token, "UTF-8")}&mon=$monitorIndex&w=$maxW&q=$quality"
        val req = Request.Builder().url(url).build()
        screenWs = http.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                onScreenFrame(bytes.toByteArray())
            }
        })
    }

    fun stopScreenStream() {
        try { screenWs?.close(1000, "tab_left") } catch (_: Exception) {}
        screenWs = null
    }

    fun disconnectControl() {
        stopScreenStream()
        try { controlWs?.close(1000, "disconnect") } catch (_: Exception) {}
        controlWs = null
        isConnected = false
    }

    fun send(obj: JSONObject) {
        try { controlWs?.send(obj.toString()) } catch (_: Exception) {}
    }

    fun sendMouseMove(dx: Int, dy: Int) = send(JSONObject().put("type", "mouse_move").put("dx", dx).put("dy", dy))
    fun sendMouseBtn(button: String, action: String) = send(JSONObject().put("type", "mouse_btn").put("button", button).put("action", action))
    fun sendScroll(dx: Int, dy: Int) = send(JSONObject().put("type", "mouse_scroll").put("dx", dx).put("dy", dy))
    fun sendTouchAbs(nx: Float, ny: Float, action: String, button: String = "left", mon: Int = 1) =
        send(JSONObject().put("type", "touch_abs").put("nx", nx.toDouble()).put("ny", ny.toDouble()).put("action", action).put("button", button).put("mon", mon))
    fun sendKey(key: String) = send(JSONObject().put("type", "key").put("key", key))
    fun sendHotkey(vararg keys: String) = send(JSONObject().put("type", "hotkey").put("keys", JSONArray(keys.toList())))
    fun sendTypeText(text: String) = send(JSONObject().put("type", "type_text").put("text", text))
    fun sendClipboard(text: String) = send(JSONObject().put("type", "clipboard_set").put("text", text))
    fun sendAvStop(what: String) = send(JSONObject().put("type", "av_stop").put("what", what))
}
