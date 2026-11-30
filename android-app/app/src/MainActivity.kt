package com.syncora.app

import android.Manifest
import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Syncora v1.0.0 — iOS-Style Soft Dark Native Android Companion
 * Supports 3 pairing modes:
 *   1. Auto-Scan LAN PCs (UDP 8767) -> Telegram-style 6-digit OTP boxes (red + shake on wrong)
 *   2. Manual IP Connect -> PC Dashboard Connect / Cancel approval
 *   3. QR Code Scan -> PC Dashboard Connect / Cancel approval
 */
class MainActivity : AppCompatActivity() {

    private var webView: WebView? = null
    private val ioExecutor = Executors.newCachedThreadPool()
    private val activePolling = AtomicBoolean(false)
    private var pcListContainer: LinearLayout? = null
    private var scanStatusView: TextView? = null
    private var pendingDialog: AlertDialog? = null

    data class DiscoveredPC(val name: String, val ip: String, val port: Int)

    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@registerForActivityResult
        handleQrResult(contents.trim())
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            Toast.makeText(this, "Permission required — open Settings to enable", Toast.LENGTH_SHORT).show()
        }
    }

    inner class SyncoraNativeBridge {
        @JavascriptInterface fun getPhoneServerUrl(): String = SyncoraBridgeService.serverUrl
        @JavascriptInterface fun getPhoneServerToken(): String = SyncoraBridgeService.currentToken
        @JavascriptInterface fun getDeviceName(): String = "${Build.MANUFACTURER} ${Build.MODEL}"

        @JavascriptInterface
        fun performRemoteControl(jsonStr: String) {
            val svc = SyncoraAccessibilityService.instance ?: return
            try {
                val obj = JSONObject(jsonStr)
                when (obj.optString("action").lowercase()) {
                    "tap" -> svc.performTap(obj.optDouble("x", 0.5).toFloat(), obj.optDouble("y", 0.5).toFloat())
                    "swipe" -> svc.performSwipe(
                        obj.optDouble("x1", 0.5).toFloat(),
                        obj.optDouble("y1", 0.7).toFloat(),
                        obj.optDouble("x2", 0.5).toFloat(),
                        obj.optDouble("y2", 0.3).toFloat(),
                        obj.optLong("duration", 220L)
                    )
                    "back", "home", "recents", "notifications" -> svc.performSystemAction(obj.optString("action"))
                }
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun setCameraShare(enabled: Boolean) {
            runOnUiThread {
                if (enabled) ensurePermissionOrSettings(Manifest.permission.CAMERA, "camera_asked")
            }
        }

        @JavascriptInterface
        fun setMicShare(enabled: Boolean) {
            runOnUiThread {
                if (enabled) ensurePermissionOrSettings(Manifest.permission.RECORD_AUDIO, "mic_asked")
            }
        }

        @JavascriptInterface
        fun setScreenShare(enabled: Boolean) {
            runOnUiThread {
                if (enabled && SyncoraAccessibilityService.instance == null) {
                    Toast.makeText(this@MainActivity, "Enable Syncora Accessibility for remote touch", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun disconnectToLauncher() {
            runOnUiThread {
                webView?.destroy()
                webView = null
                showDarkLauncher()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#090c14")
        window.navigationBarColor = Color.parseColor("#090c14")

        startBridgeService()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView != null) {
                    webView?.destroy()
                    webView = null
                    showDarkLauncher()
                } else {
                    finish()
                }
            }
        })

        val deepUrl = intent?.dataString
        if (!deepUrl.isNullOrBlank() && deepUrl.startsWith("http")) {
            handleQrResult(deepUrl)
        } else {
            showDarkLauncher()
        }
    }

    override fun onDestroy() {
        activePolling.set(false)
        pendingDialog?.dismiss()
        super.onDestroy()
    }

    private fun startBridgeService() {
        val svcIntent = Intent(this, SyncoraBridgeService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svcIntent)
            } else {
                startService(svcIntent)
            }
        } catch (_: Exception) {}
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundedBg(colorHex: String, radiusDp: Int, strokeHex: String? = null, strokeDp: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(colorHex))
            if (strokeHex != null) {
                setStroke(dp(strokeDp), Color.parseColor(strokeHex))
            }
        }
    }

    private fun ensurePermissionOrSettings(permission: String, prefKey: String) {
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
            return
        }
        val prefs = getSharedPreferences("syncora", MODE_PRIVATE)
        val askedBefore = prefs.getBoolean(prefKey, false)
        if (askedBefore && !shouldShowRequestPermissionRationale(permission)) {
            Toast.makeText(this, "Please enable permission in App Settings", Toast.LENGTH_LONG).show()
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } else {
            prefs.edit().putBoolean(prefKey, true).apply()
            permissionLauncher.launch(permission)
        }
    }

    private fun showDarkLauncher() {
        activePolling.set(false)
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#090c14"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(36), dp(22), dp(28))
            setBackgroundColor(Color.parseColor("#090c14"))
        }

        // Header with App Icon + Title
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(24))
        }
        val logoView = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                marginEnd = dp(14)
            }
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = "Syncora"
            textSize = 26f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#f8fafc"))
        })
        titleCol.addView(TextView(this).apply {
            text = "Connect to your PC"
            textSize = 13f
            setTextColor(Color.parseColor("#8b98b2"))
        })
        header.addView(logoView)
        header.addView(titleCol)
        root.addView(header)

        // Card 1: Auto-Scan LAN PCs
        val scanCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#131926", 20)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }

        val scanHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val scanTitle = TextView(this).apply {
            text = "Nearby PCs"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#f1f5f9"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val rescanBtn = TextView(this).apply {
            text = "Scan"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38bdf8"))
            background = roundedBg("#1c283d", 12)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { scanLanPcs() }
        }
        scanHeader.addView(scanTitle)
        scanHeader.addView(rescanBtn)
        scanCard.addView(scanHeader)

        scanStatusView = TextView(this).apply {
            text = "Scanning local Wi-Fi..."
            textSize = 12f
            setTextColor(Color.parseColor("#64748b"))
            setPadding(0, dp(8), 0, dp(8))
        }
        scanCard.addView(scanStatusView)

        pcListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scanCard.addView(pcListContainer)
        root.addView(scanCard)

        // Card 2: Manual IP Connect
        val ipCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#131926", 20)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }
        ipCard.addView(TextView(this).apply {
            text = "Manual IP"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#f1f5f9"))
            setPadding(0, 0, 0, dp(10))
        })

        val prefs = getSharedPreferences("syncora", MODE_PRIVATE)
        val ipInput = EditText(this).apply {
            hint = "192.168.1.10"
            setText(prefs.getString("last_pc_ip", ""))
            setTextColor(Color.parseColor("#f8fafc"))
            setHintTextColor(Color.parseColor("#54627a"))
            background = roundedBg("#0c101a", 14, "#1e293b", 1)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        ipCard.addView(ipInput)

        val connectBtn = Button(this).apply {
            text = "Connect"
            isAllCaps = false
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg("#0ea5e9", 14)
            setPadding(0, dp(12), 0, dp(12))
            setOnClickListener {
                val raw = ipInput.text.toString().trim()
                if (raw.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Enter PC IP address", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                prefs.edit().putString("last_pc_ip", raw).apply()
                val baseUrl = normalizeBaseUrl(raw)
                startApprovalPairing(baseUrl, "ip")
            }
        }
        ipCard.addView(connectBtn)
        root.addView(ipCard)

        // Card 3: QR Code Scan + Storage Access
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        val qrBtn = Button(this).apply {
            text = "Scan QR Code"
            isAllCaps = false
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#f8fafc"))
            background = roundedBg("#1c2436", 16)
            setPadding(dp(12), dp(14), dp(12), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { launchQrScanner() }
        }
        val storageBtn = Button(this).apply {
            text = "Phone Storage"
            isAllCaps = false
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38bdf8"))
            background = roundedBg("#131d2e", 16)
            setPadding(dp(12), dp(14), dp(12), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
            setOnClickListener { requestAllFilesAccess() }
        }
        actionRow.addView(qrBtn)
        actionRow.addView(storageBtn)
        root.addView(actionRow)

        scroll.addView(root)
        setContentView(scroll)

        scanLanPcs()
    }

    private fun normalizeBaseUrl(raw: String): String {
        var s = raw.trim().removeSuffix("/")
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            s = "http://$s"
        }
        return try {
            val u = URL(s)
            val port = if (u.port > 0) u.port else 8765
            "${u.protocol}://${u.host}:$port"
        } catch (_: Exception) {
            if (s.count { it == ':' } < 2) "$s:8765" else s
        }
    }

    private fun launchQrScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("Scan Syncora PC QR Code")
            setBeepEnabled(false)
            setOrientationLocked(true)
        }
        qrLauncher.launch(options)
    }

    private fun handleQrResult(contents: String) {
        if (!contents.startsWith("http://") && !contents.startsWith("https://")) {
            showConnectionFailed("Invalid Syncora QR code")
            return
        }
        val baseUrl = normalizeBaseUrl(contents)
        startApprovalPairing(baseUrl, "qr")
    }

    // ---------------- Mode 1: Auto-Scan UDP Discovery ----------------
    private fun scanLanPcs() {
        scanStatusView?.text = "Scanning local Wi-Fi..."
        pcListContainer?.removeAllViews()

        ioExecutor.execute {
            val found = linkedMapOf<String, DiscoveredPC>()
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket().apply {
                    broadcast = true
                    soTimeout = 1600
                }
                val payload = "SYNCORA_DISCOVER".toByteArray(Charsets.UTF_8)
                val targets = mutableSetOf<InetAddress>()
                try { targets.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) {}
                try {
                    val ifaces = NetworkInterface.getNetworkInterfaces()
                    while (ifaces.hasMoreElements()) {
                        val iface = ifaces.nextElement()
                        if (!iface.isUp || iface.isLoopback) continue
                        for (addr in iface.interfaceAddresses) {
                            addr.broadcast?.let { targets.add(it) }
                        }
                    }
                } catch (_: Exception) {}

                for (target in targets) {
                    try {
                        socket.send(DatagramPacket(payload, payload.size, target, 8767))
                    } catch (_: Exception) {}
                }

                val buf = ByteArray(1024)
                val endAt = System.currentTimeMillis() + 1800L
                while (System.currentTimeMillis() < endAt) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        socket.receive(pkt)
                        val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                        val obj = JSONObject(text)
                        if (obj.optString("app") == "Syncora") {
                            val ip = obj.optString("ip", pkt.address.hostAddress ?: "")
                            val port = obj.optInt("port", 8765)
                            val name = obj.optString("name", "Syncora PC")
                            if (ip.isNotBlank()) {
                                found["$ip:$port"] = DiscoveredPC(name, ip, port)
                            }
                        }
                    } catch (_: Exception) {
                        break
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { socket?.close() } catch (_: Exception) {}
            }

            runOnUiThread {
                val list = found.values.toList()
                pcListContainer?.removeAllViews()
                if (list.isEmpty()) {
                    scanStatusView?.text = "No PC found on Wi-Fi — start Syncora on PC or enter IP below"
                } else {
                    scanStatusView?.text = "Tap your PC to pair with 6-digit code"
                    for (pc in list) {
                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            background = roundedBg("#1a2336", 14)
                            setPadding(dp(14), dp(12), dp(14), dp(12))
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { topMargin = dp(8) }
                            setOnClickListener { startOtpPairing(pc) }
                        }
                        val col = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        col.addView(TextView(this).apply {
                            text = pc.name
                            textSize = 15f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(Color.parseColor("#f8fafc"))
                        })
                        col.addView(TextView(this).apply {
                            text = "${pc.ip}:${pc.port}"
                            textSize = 12f
                            setTextColor(Color.parseColor("#7e8fa8"))
                        })
                        val badge = TextView(this).apply {
                            text = "Pair"
                            textSize = 12f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(Color.parseColor("#38bdf8"))
                            background = roundedBg("#11283d", 10)
                            setPadding(dp(12), dp(6), dp(12), dp(6))
                        }
                        row.addView(col)
                        row.addView(badge)
                        pcListContainer?.addView(row)
                    }
                }
            }
        }
    }

    // ---------------- Mode 1b: Telegram-Style 6-Digit OTP Dialog ----------------
    private fun startOtpPairing(pc: DiscoveredPC) {
        val baseUrl = "http://${pc.ip}:${pc.port}"
        ioExecutor.execute {
            val req = JSONObject()
                .put("method", "scan")
                .put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}")
            val res = httpPostJson("$baseUrl/api/pair/request", req.toString())
            runOnUiThread {
                val reqId = res?.optString("req_id", "") ?: ""
                if (reqId.isBlank()) {
                    showConnectionFailed("Could not reach ${pc.name}")
                } else {
                    showTelegramOtpDialog(baseUrl, pc.name, reqId)
                }
            }
        }
    }

    private fun showTelegramOtpDialog(baseUrl: String, pcName: String, reqId: String) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(22), dp(20), dp(18))
            setBackgroundColor(Color.parseColor("#131926"))
        }

        container.addView(TextView(this).apply {
            text = "Enter 6-Digit Code"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#f8fafc"))
            gravity = Gravity.CENTER
        })
        val sub = TextView(this).apply {
            text = "Check the code shown on $pcName"
            textSize = 13f
            setTextColor(Color.parseColor("#8b98b2"))
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(18))
        }
        container.addView(sub)

        val boxRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val boxes = ArrayList<EditText>(6)
        val errText = TextView(this).apply {
            text = ""
            textSize = 12f
            setTextColor(Color.parseColor("#f87171"))
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }

        val dialog = AlertDialog.Builder(this)
            .setView(container)
            .setNegativeButton("Cancel", null)
            .create()

        fun setBoxBorders(strokeColor: String) {
            for (b in boxes) {
                b.background = roundedBg("#0c101a", 12, strokeColor, 2)
            }
        }

        fun submitIfComplete() {
            val code = boxes.joinToString("") { it.text.toString().trim() }
            if (code.length != 6) return
            ioExecutor.execute {
                val payload = JSONObject().put("req_id", reqId).put("code", code).toString()
                val res = httpPostJson("$baseUrl/api/pair/verify-otp", payload)
                runOnUiThread {
                    if (res != null && res.optBoolean("ok", false)) {
                        val token = res.optString("token", "")
                        dialog.dismiss()
                        openCompanionWebView("$baseUrl/?token=$token")
                    } else {
                        // Wrong OTP: turn red + shake animation + clear
                        setBoxBorders("#ef4444")
                        errText.text = "Incorrect code — try again"
                        ObjectAnimator.ofFloat(
                            boxRow, "translationX",
                            0f, -22f, 22f, -16f, 16f, -8f, 8f, 0f
                        ).apply {
                            duration = 420
                            start()
                        }
                        boxRow.postDelayed({
                            for (b in boxes) b.setText("")
                            setBoxBorders("#2a3750")
                            boxes.firstOrNull()?.requestFocus()
                        }, 460)
                    }
                }
            }
        }

        for (i in 0 until 6) {
            val et = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                gravity = Gravity.CENTER
                textSize = 20f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#f8fafc"))
                background = roundedBg("#0c101a", 12, "#2a3750", 2)
                filters = arrayOf(InputFilter.LengthFilter(1))
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(52)).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
            }
            et.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val str = s?.toString() ?: ""
                    if (str.length == 1) {
                        et.background = roundedBg("#0c101a", 12, "#38bdf8", 2)
                        if (i < 5) boxes[i + 1].requestFocus() else submitIfComplete()
                    }
                }
            })
            et.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DEL && event.action == KeyEvent.ACTION_DOWN && et.text.isEmpty() && i > 0) {
                    boxes[i - 1].requestFocus()
                    boxes[i - 1].setText("")
                    true
                } else false
            }
            boxes.add(et)
            boxRow.addView(et)
        }

        container.addView(boxRow)
        container.addView(errText)
        dialog.show()
        boxes.firstOrNull()?.requestFocus()
    }

    // ---------------- Mode 2 & 3: Manual IP / QR -> PC Connect / Cancel ----------------
    private fun startApprovalPairing(baseUrl: String, method: String) {
        activePolling.set(true)
        pendingDialog?.dismiss()
        pendingDialog = AlertDialog.Builder(this)
            .setTitle("Waiting for PC")
            .setMessage("Click Connect on your PC Dashboard to approve this connection...")
            .setCancelable(true)
            .setNegativeButton("Cancel") { _, _ -> activePolling.set(false) }
            .setOnCancelListener { activePolling.set(false) }
            .create()
        pendingDialog?.show()

        ioExecutor.execute {
            val req = JSONObject()
                .put("method", method)
                .put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}")
            val res = httpPostJson("$baseUrl/api/pair/request", req.toString())
            val reqId = res?.optString("req_id", "") ?: ""
            if (reqId.isBlank()) {
                runOnUiThread {
                    pendingDialog?.dismiss()
                    showConnectionFailed("Could not reach PC at $baseUrl")
                }
                return@execute
            }

            val deadline = System.currentTimeMillis() + 45_000L
            while (activePolling.get() && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(700) } catch (_: Exception) { break }
                val st = httpGetJson("$baseUrl/api/pair/status?req_id=$reqId")
                val status = st?.optString("status", "") ?: ""
                if (status == "approved") {
                    val token = st?.optString("token", "") ?: ""
                    activePolling.set(false)
                    runOnUiThread {
                        pendingDialog?.dismiss()
                        openCompanionWebView("$baseUrl/?token=$token")
                    }
                    return@execute
                } else if (status == "rejected" || status == "not_found") {
                    activePolling.set(false)
                    runOnUiThread {
                        pendingDialog?.dismiss()
                        showConnectionFailed("Connection cancelled on PC")
                    }
                    return@execute
                }
            }

            if (activePolling.getAndSet(false)) {
                runOnUiThread {
                    pendingDialog?.dismiss()
                    showConnectionFailed("Connection timed out")
                }
            }
        }
    }

    private fun showConnectionFailed(reason: String) {
        AlertDialog.Builder(this)
            .setTitle("Connection Failed")
            .setMessage(reason)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun httpPostJson(urlStr: String, jsonBody: String): JSONObject? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 4000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            val text = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            conn.disconnect()
            JSONObject(text)
        } catch (_: Exception) {
            null
        }
    }

    private fun httpGetJson(urlStr: String): JSONObject? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4000
                readTimeout = 4000
            }
            val text = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            conn.disconnect()
            JSONObject(text)
        } catch (_: Exception) {
            null
        }
    }

    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } else {
            Toast.makeText(this, "Phone storage access already enabled", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openCompanionWebView(url: String) {
        val wv = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#090c14"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = true
            addJavascriptInterface(SyncoraNativeBridge(), "SyncoraNative")
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest?) {
                    request?.grant(request.resources)
                }
            }
            loadUrl(url)
        }
        webView = wv
        setContentView(wv)
    }
}
