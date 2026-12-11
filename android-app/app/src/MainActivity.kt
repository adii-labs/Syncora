package com.syncora.app

import android.Manifest
import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.IntentFilter
import android.os.BatteryManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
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
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.camera.CenterCropStrategy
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
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Syncora v1.0.0 — Native Android Companion
 * - Big Brand Header + Manual IP (top, 10.x.x.x) + Inline Portrait Square QR Scanner (center) + Nearby PCs (bottom)
 * - OTP Dialog polls PC status so PC Dismiss immediately closes dialog with Connection Failed
 * - Smart Android Back Button (SyncoraHandleBack -> moveTaskToBack without disconnecting)
 * - Landscape Immersive Fullscreen, WebView File Upload & DownloadManager, MediaProjection Screen Share, Share-to-Syncora
 */
class MainActivity : AppCompatActivity() {

    private var webView: WebView? = null
    private val ioExecutor = Executors.newCachedThreadPool()
    private val activePolling = AtomicBoolean(false)
    private val otpPolling = AtomicBoolean(false)

    private var pcListContainer: LinearLayout? = null
    private var scanStatusView: TextView? = null
    private var pendingDialog: AlertDialog? = null

    private var qrFrame: FrameLayout? = null
    private var inlineScanner: DecoratedBarcodeView? = null
    private var qrPlaceholder: LinearLayout? = null
    private var qrCameraActive = false

    private var currentPcBaseUrl: String = ""
    private var currentPcToken: String = ""
    private var screenCapture: PhoneScreenCapture? = null
    private var avStreamer: CameraMicStreamer? = null
    private var pendingPermAction: String? = null
    @Volatile private var lastClipText: String = ""
    private var clipListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var pendingUploadPcDir: String = ""
    private var pendingDlPcPath: String = ""
    private var pendingDlName: String = ""
    private var pendingDlIsDir: Boolean = false
    private var pendingCamFacing: String = "front"
    private var usbPromptShownForPlug: Boolean = false
    private var usbDialog: AlertDialog? = null
    private var usbReceiver: BroadcastReceiver? = null

    private val downloadFolderLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val treeUri = res.data?.data ?: return@registerForActivityResult
        if (pendingDlPcPath.isBlank() || currentPcBaseUrl.isBlank()) return@registerForActivityResult
        downloadIntoDocumentTree(treeUri, pendingDlPcPath, pendingDlName, pendingDlIsDir)
    }

    private val folderPickerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val treeUri = res.data?.data ?: return@registerForActivityResult
        val destDir = pendingUploadPcDir
        if (destDir.isBlank() || currentPcBaseUrl.isBlank()) return@registerForActivityResult
        uploadDocumentTree(treeUri, destDir)
    }

    data class DiscoveredPC(val name: String, val ip: String, val port: Int)

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val act = pendingPermAction
        pendingPermAction = null
        if (!granted) {
            if (act == "cam") notifyWebAv("cam", false, "Camera permission denied")
            else if (act == "mic") notifyWebAv("mic", false, "Mic permission denied")
            else Toast.makeText(this, "Permission required — open App Settings to enable", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        when (act) {
            "qr" -> if (qrFrame != null && !qrCameraActive) startInlineQrScanner()
            "cam" -> startNativeCam(pendingCamFacing)
            "mic" -> startNativeMic()
        }
    }

    private val filePickerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val cb = fileChooserCallback
        fileChooserCallback = null
        if (cb == null) return@registerForActivityResult
        if (res.resultCode != Activity.RESULT_OK || res.data == null) {
            cb.onReceiveValue(null)
            return@registerForActivityResult
        }
        val data = res.data!!
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
        } ?: data.data?.let { uris.add(it) }
        cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private val screenCaptureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null && currentPcBaseUrl.isNotBlank()) {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(res.resultCode, res.data!!)
            if (proj != null) {
                screenCapture?.stop()
                screenCapture = PhoneScreenCapture(proj, currentPcBaseUrl, currentPcToken).apply { start(18, captureAudio = true) }
                Toast.makeText(this, "Phone Screen Share LIVE on PC", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "Screen Share permission cancelled", Toast.LENGTH_SHORT).show()
        }
    }

    inner class SyncoraNativeBridge {
        @JavascriptInterface fun getPhoneServerUrl(): String = SyncoraBridgeService.serverUrl
        @JavascriptInterface fun getPhoneServerToken(): String = SyncoraBridgeService.currentToken
        @JavascriptInterface fun hasAllFilesAccess(): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) android.os.Environment.isExternalStorageManager() else true
        @JavascriptInterface fun requestAllFilesAccess() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !android.os.Environment.isExternalStorageManager()) {
                runOnUiThread {
                    try {
                        val intent = Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                        intent.data = Uri.parse("package:$packageName")
                        startActivity(intent)
                    } catch (_: Exception) {
                        startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                }
            }
        }
        @JavascriptInterface
        fun setPhoneClipboard(text: String) {
            if (text.isBlank() || text == lastClipText) return
            lastClipText = text
            runOnUiThread {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Syncora", text))
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun pickFolderToUpload(destPcPath: String) {
            runOnUiThread {
                pendingUploadPcDir = destPcPath
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                folderPickerLauncher.launch(intent)
            }
        }

        @JavascriptInterface fun getDeviceName(): String = "${Build.MANUFACTURER} ${Build.MODEL}"

        @JavascriptInterface
        fun setCameraShare(enabled: Boolean) {
            runOnUiThread {
                if (enabled) {
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        startNativeCam()
                    } else {
                        pendingPermAction = "cam"
                        permissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                } else {
                    avStreamer?.stopCameraStream()
                    notifyWebAv("cam", false, "Camera stopped")
                }
            }
        }

        @JavascriptInterface
        fun setCameraLens(facing: String, enabled: Boolean) {
            runOnUiThread {
                val target = facing.lowercase()
                if (enabled) {
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        startNativeCam(target)
                    } else {
                        pendingCamFacing = target
                        pendingPermAction = "cam"
                        permissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                } else {
                    avStreamer?.stopCameraStream(target)
                    val anyOn = avStreamer?.isAnyCameraRunning() == true
                    notifyWebAv("cam", anyOn, "${target.uppercase()} camera stopped")
                }
            }
        }

        @JavascriptInterface
        fun downloadToChosenFolder(pcPath: String, itemName: String, isDir: Boolean) {
            runOnUiThread {
                pendingDlPcPath = pcPath
                pendingDlName = itemName
                pendingDlIsDir = isDir
                Toast.makeText(this@MainActivity, "Choose folder to save $itemName", Toast.LENGTH_SHORT).show()
                downloadFolderLauncher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
            }
        }

        @JavascriptInterface
        fun setMicShare(enabled: Boolean) {
            runOnUiThread {
                if (enabled) {
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        startNativeMic()
                    } else {
                        pendingPermAction = "mic"
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                } else {
                    avStreamer?.stopMicStream()
                    notifyWebAv("mic", false, "Mic stopped")
                }
            }
        }

        @JavascriptInterface
        fun setScreenShare(enabled: Boolean) {
            runOnUiThread {
                if (enabled) {
                    val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
                } else {
                    screenCapture?.stop()
                    screenCapture = null
                }
            }
        }

        @JavascriptInterface
        fun setFullscreenMode(landscape: Boolean) {
            runOnUiThread {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                if (landscape) {
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    controller.hide(WindowInsetsCompat.Type.systemBars())
                } else {
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    controller.show(WindowInsetsCompat.Type.systemBars())
                }
            }
        }

        @JavascriptInterface
        fun disconnectToLauncher() {
            runOnUiThread {
                screenCapture?.stop(); screenCapture = null; avStreamer?.stopAll(); avStreamer = null
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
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
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipListener = ClipboardManager.OnPrimaryClipChangedListener {
                val txt = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
                if (txt.isNotBlank() && txt != lastClipText) {
                    lastClipText = txt
                    val escaped = JSONObject.quote(txt)
                    webView?.post {
                        webView?.evaluateJavascript("window.onPhoneClipboardChanged && window.onPhoneClipboardChanged($escaped)", null)
                    }
                }
            }
            cm.addPrimaryClipChangedListener(clipListener!!)
        } catch (_: Exception) {}

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (wv != null) {
                    wv.evaluateJavascript("window.SyncoraHandleBack ? window.SyncoraHandleBack() : false") { res ->
                        if (res != "true") {
                            // Minimize app cleanly WITHOUT disconnecting PC session!
                            moveTaskToBack(true)
                        }
                    }
                } else if (qrCameraActive) {
                    stopInlineQrScanner()
                } else {
                    moveTaskToBack(true)
                }
            }
        })

        registerUsbWatcher()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(inIntent: Intent?) {
        val action = inIntent?.action
        if (action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE) {
            val uris = extractSharedUris(inIntent)
            if (uris.isNotEmpty()) {
                if (webView == null) showDarkLauncher()
                showShareUploadPicker(uris)
                return
            }
        }
        val deepUrl = inIntent?.dataString
        if (!deepUrl.isNullOrBlank() && deepUrl.startsWith("http")) {
            handleQrResult(deepUrl)
        } else if (webView == null) {
            showDarkLauncher()
        }
    }

    private fun extractSharedUris(inIntent: Intent): List<Uri> {
        val out = mutableListOf<Uri>()
        if (inIntent.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val u = inIntent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            if (u != null) out.add(u)
        } else if (inIntent.action == Intent.ACTION_SEND_MULTIPLE) {
            @Suppress("DEPRECATION")
            val list = inIntent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            if (list != null) out.addAll(list)
        }
        return out
    }

    override fun onResume() {
        super.onResume()
        if (qrCameraActive) inlineScanner?.resume()
    }

    override fun onPause() {
        super.onPause()
        inlineScanner?.pause()
    }

    override fun onDestroy() {
        activePolling.set(false)
        otpPolling.set(false)
        screenCapture?.stop()
        avStreamer?.stopAll()
        usbDialog?.dismiss()
        try { usbReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        pendingDialog?.dismiss()
        super.onDestroy()
    }

    private fun getOrCreateAvStreamer(): CameraMicStreamer? {
        if (currentPcBaseUrl.isBlank()) return null
        if (avStreamer == null) {
            avStreamer = CameraMicStreamer(currentPcBaseUrl, currentPcToken) { notice ->
                runOnUiThread { Toast.makeText(this, notice, Toast.LENGTH_LONG).show() }
            }
        }
        return avStreamer
    }

    private fun startNativeCam(facing: String = "front") {
        val st = getOrCreateAvStreamer()
        if (st == null) { notifyWebAv("cam", false, "Not connected to PC"); return }
        st.startCameraStream(this, facing)
        notifyWebAv("cam", true, "${facing.uppercase()} camera LIVE on PC")
    }

    private fun startNativeMic() {
        val st = getOrCreateAvStreamer()
        if (st == null) { notifyWebAv("mic", false, "Not connected to PC"); return }
        st.startMicStream()
        notifyWebAv("mic", true, "Mic LIVE on PC")
    }

    private fun notifyWebAv(kind: String, ok: Boolean, msg: String) {
        val safeMsg = msg.replace("'", "")
        webView?.post {
            webView?.evaluateJavascript("window.onSyncoraAvResult && window.onSyncoraAvResult('$kind', $ok, '$safeMsg')", null)
        }
    }

    private fun startBridgeService() {
        val svcIntent = Intent(this, SyncoraBridgeService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svcIntent)
            else startService(svcIntent)
        } catch (_: Exception) {}
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundedBg(colorHex: String, radiusDp: Int, strokeHex: String? = null, strokeDp: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(colorHex))
            if (strokeHex != null) setStroke(dp(strokeDp), Color.parseColor(strokeHex))
        }
    }

    private fun ensurePermissionOrSettings(permission: String, prefKey: String): Boolean {
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) return true
        val prefs = getSharedPreferences("syncora", MODE_PRIVATE)
        val askedBefore = prefs.getBoolean(prefKey, false)
        if (askedBefore && !shouldShowRequestPermissionRationale(permission)) {
            Toast.makeText(this, "Please enable permission in App Settings", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
        } else {
            prefs.edit().putBoolean(prefKey, true).apply()
            permissionLauncher.launch(permission)
        }
        return false
    }

    // ---------------- LAUNCHER UI (Big Header -> Manual IP Top -> Inline Square QR Center -> Nearby PCs Bottom) ----------------
    private fun showDarkLauncher() {
        activePolling.set(false)
        otpPolling.set(false)
        stopInlineQrScanner()

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#090c14"))
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(34), dp(20), dp(28))
            setBackgroundColor(Color.parseColor("#090c14"))
        }

        // 1. BIG BRAND HEADER
        val brandBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 0, 0, dp(22))
        }
        brandBox.addView(ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = LinearLayout.LayoutParams(dp(74), dp(74)).apply { bottomMargin = dp(10) }
        })
        brandBox.addView(TextView(this).apply {
            text = "Syncora"
            textSize = 30f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#f8fafc"))
            gravity = Gravity.CENTER
        })
        brandBox.addView(TextView(this).apply {
            text = "Wireless Phone ↔ PC Companion"
            textSize = 13f
            setTextColor(Color.parseColor("#8b98b2"))
            gravity = Gravity.CENTER
        })
        root.addView(brandBox)

        // 2. TOP CARD: MANUAL IP (10.x.x.x placeholder)
        val ipCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#131926", 20)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }
        ipCard.addView(TextView(this).apply {
            text = "Connect by IP"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#f1f5f9"))
            setPadding(0, 0, 0, dp(10))
        })

        val prefs = getSharedPreferences("syncora", MODE_PRIVATE)
        val ipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val ipInput = EditText(this).apply {
            hint = "10.x.x.x"
            setText(prefs.getString("last_pc_ip", ""))
            setTextColor(Color.parseColor("#f8fafc"))
            setHintTextColor(Color.parseColor("#54627a"))
            background = roundedBg("#0c101a", 13, "#1e293b", 1)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        val connectBtn = Button(this).apply {
            text = "Connect"
            isAllCaps = false
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg("#0ea5e9", 13)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setOnClickListener {
                val raw = ipInput.text.toString().trim()
                if (raw.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Enter PC IP address", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                prefs.edit().putString("last_pc_ip", raw).apply()
                startApprovalPairing(normalizeBaseUrl(raw), "ip")
            }
        }
        ipRow.addView(ipInput)
        ipRow.addView(connectBtn)
        ipCard.addView(ipRow)
        root.addView(ipCard)

        // 3. CENTER: INLINE SQUARE QR SCANNER BOX (Camera OFF until tapped, stays Portrait Y-axis!)
        val qrWrap = FrameLayout(this).apply {
            background = roundedBg("#101726", 24, "#253552", 2)
            layoutParams = LinearLayout.LayoutParams(dp(226), dp(226)).apply {
                bottomMargin = dp(18)
                gravity = Gravity.CENTER_HORIZONTAL
            }
            clipToOutline = true
        }
        qrFrame = qrWrap

        val ph = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setOnClickListener {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    startInlineQrScanner()
                } else {
                    pendingPermAction = "qr"
                    permissionLauncher.launch(Manifest.permission.CAMERA)
                }
            }
        }
        ph.addView(TextView(this).apply {
            text = "[  QR  ]"
            textSize = 26f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38bdf8"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        })
        ph.addView(TextView(this).apply {
            text = "Scan QR"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#f1f5f9"))
            gravity = Gravity.CENTER
        })
        ph.addView(TextView(this).apply {
            text = "Tap to open camera"
            textSize = 12f
            setTextColor(Color.parseColor("#7e8fa8"))
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, 0)
        })
        qrPlaceholder = ph
        qrWrap.addView(ph)
        root.addView(qrWrap)

        // 4. BOTTOM CARD: NEARBY PCs (Auto-Scan LAN)
        val scanCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#131926", 20)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val scanHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        scanHeader.addView(TextView(this).apply {
            text = "Nearby PCs"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#f1f5f9"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        scanHeader.addView(TextView(this).apply {
            text = "Scan"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38bdf8"))
            background = roundedBg("#1c283d", 10)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            setOnClickListener { scanLanPcs() }
        })
        scanCard.addView(scanHeader)

        scanStatusView = TextView(this).apply {
            text = "Scanning local Wi-Fi..."
            textSize = 12f
            setTextColor(Color.parseColor("#64748b"))
            setPadding(0, dp(6), 0, dp(6))
        }
        scanCard.addView(scanStatusView)

        pcListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scanCard.addView(pcListContainer)
        root.addView(scanCard)

        scroll.addView(root)
        setContentView(scroll)

        scanLanPcs()
        checkUsbAndPrompt()
    }

    private fun startInlineQrScanner() {
        val frame = qrFrame ?: return
        stopInlineQrScanner()
        qrPlaceholder?.visibility = View.GONE
        val bv = DecoratedBarcodeView(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            barcodeView.previewScalingStrategy = CenterCropStrategy()
            scaleX = 3.0f
            scaleY = 3.0f
            statusView?.visibility = View.GONE
            setOnClickListener { stopInlineQrScanner() }
        }
        inlineScanner = bv
        frame.addView(bv)
        qrCameraActive = true
        bv.decodeSingle(object : BarcodeCallback {
            override fun barcodeResult(result: BarcodeResult?) {
                val txt = result?.text?.trim() ?: return
                runOnUiThread {
                    stopInlineQrScanner()
                    handleQrResult(txt)
                }
            }
        })
        bv.resume()
    }

    private fun stopInlineQrScanner() {
        qrCameraActive = false
        inlineScanner?.let { bv ->
            try { bv.pause() } catch (_: Exception) {}
            qrFrame?.removeView(bv)
        }
        inlineScanner = null
        qrPlaceholder?.visibility = View.VISIBLE
    }

    private fun registerUsbWatcher() {
        if (usbReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction("android.hardware.usb.action.USB_STATE")
        }
        val rcv = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val act = intent?.action ?: return
                if (act == Intent.ACTION_POWER_DISCONNECTED) {
                    usbPromptShownForPlug = false
                    usbDialog?.dismiss()
                } else if (act == "android.hardware.usb.action.USB_STATE") {
                    val connected = intent.getBooleanExtra("connected", false)
                    if (!connected) {
                        usbPromptShownForPlug = false
                        usbDialog?.dismiss()
                    } else if (webView == null) {
                        checkUsbAndPrompt()
                    }
                } else if (act == Intent.ACTION_POWER_CONNECTED && webView == null) {
                    checkUsbAndPrompt()
                }
            }
        }
        usbReceiver = rcv
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(rcv, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(rcv, filter)
            }
        } catch (_: Exception) {}
    }

    private fun isUsbCablePlugged(): Boolean {
        return try {
            val st = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val plugged = st?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1
            plugged == BatteryManager.BATTERY_PLUGGED_USB
        } catch (_: Exception) { false }
    }

    private fun checkUsbAndPrompt() {
        if (webView != null || usbPromptShownForPlug) return
        if (!isUsbCablePlugged()) return
        ioExecutor.execute {
            val info = httpGetJson("http://127.0.0.1:8765/api/info")
            val pcName = info?.optString("pc_name", "")?.ifBlank { info.optString("hostname", "PC") } ?: ""
            if (pcName.isNotBlank() && webView == null && !usbPromptShownForPlug) {
                usbPromptShownForPlug = true
                runOnUiThread {
                    if (webView != null || isFinishing) return@runOnUiThread
                    usbDialog?.dismiss()
                    usbDialog = AlertDialog.Builder(this)
                        .setTitle("USB Connected")
                        .setMessage("Connect to $pcName via USB cable?")
                        .setNegativeButton("Later", null)
                        .setPositiveButton("Connect to USB") { _, _ ->
                            startApprovalPairing("http://127.0.0.1:8765", "ip")
                        }
                        .create()
                    usbDialog?.show()
                }
            }
        }
    }

    private fun downloadIntoDocumentTree(treeUri: Uri, pcPath: String, itemName: String, isDir: Boolean) {
        Toast.makeText(this, "Downloading $itemName...", Toast.LENGTH_SHORT).show()
        ioExecutor.execute {
            try {
                val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
                val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
                val dirCache = hashMapOf("" to rootDocUri)

                fun ensureSubDir(relPath: String): Uri {
                    val norm = relPath.trim('/').replace("\\", "/")
                    if (norm.isEmpty()) return rootDocUri
                    dirCache[norm]?.let { return it }
                    val parts = norm.split("/").filter { it.isNotEmpty() }
                    var curKey = ""
                    var curUri = rootDocUri
                    for (seg in parts) {
                        curKey = if (curKey.isEmpty()) seg else "$curKey/$seg"
                        val cached = dirCache[curKey]
                        if (cached != null) {
                            curUri = cached
                        } else {
                            val created = DocumentsContract.createDocument(
                                contentResolver, curUri, DocumentsContract.Document.MIME_TYPE_DIR, seg
                            ) ?: curUri
                            dirCache[curKey] = created
                            curUri = created
                        }
                    }
                    return curUri
                }

                fun streamOneFile(remotePath: String, parentUri: Uri, fileName: String): Boolean {
                    val qP = URLEncoder.encode(remotePath, "UTF-8")
                    val qT = URLEncoder.encode(currentPcToken, "UTF-8")
                    val conn = (URL("$currentPcBaseUrl/api/files/download?path=$qP&token=$qT").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"; connectTimeout = 8000; readTimeout = 60000
                    }
                    if (conn.responseCode !in 200..299) { conn.disconnect(); return false }
                    val mime = conn.contentType?.substringBefore(';') ?: "application/octet-stream"
                    val outUri = DocumentsContract.createDocument(contentResolver, parentUri, mime, fileName)
                        ?: run { conn.disconnect(); return false }
                    conn.inputStream.use { ins ->
                        contentResolver.openOutputStream(outUri)?.use { outs ->
                            ins.copyTo(outs, 262144)
                        }
                    }
                    conn.disconnect()
                    return true
                }

                if (!isDir) {
                    val ok = streamOneFile(pcPath, rootDocUri, itemName)
                    runOnUiThread {
                        Toast.makeText(this, if (ok) "Saved $itemName!" else "Download failed", Toast.LENGTH_LONG).show()
                    }
                } else {
                    val qP = URLEncoder.encode(pcPath, "UTF-8")
                    val qT = URLEncoder.encode(currentPcToken, "UTF-8")
                    val tree = httpGetJson("$currentPcBaseUrl/api/files/tree?path=$qP&token=$qT")
                    if (tree == null || !tree.optBoolean("ok", false)) {
                        runOnUiThread { Toast.makeText(this, "Failed to read PC folder", Toast.LENGTH_LONG).show() }
                        return@execute
                    }
                    val folderRoot = tree.optString("root_name", itemName).ifBlank { itemName }
                    ensureSubDir(folderRoot)
                    val dirsArr = tree.optJSONArray("dirs")
                    if (dirsArr != null) {
                        for (i in 0 until dirsArr.length()) {
                            val dRel = dirsArr.optString(i, "")
                            if (dRel.isNotBlank()) ensureSubDir("$folderRoot/$dRel")
                        }
                    }
                    val filesArr = tree.optJSONArray("files")
                    val total = filesArr?.length() ?: 0
                    var okCount = 0
                    if (filesArr != null) {
                        for (i in 0 until total) {
                            val fObj = filesArr.getJSONObject(i)
                            val fRemote = fObj.getString("path")
                            val fRel = fObj.getString("rel")
                            val fName = fObj.getString("name")
                            val parentRel = if (fRel.contains('/')) "$folderRoot/${fRel.substringBeforeLast('/')}" else folderRoot
                            val parentUri = ensureSubDir(parentRel)
                            if (streamOneFile(fRemote, parentUri, fName)) okCount++
                        }
                    }
                    runOnUiThread {
                        Toast.makeText(this, "Saved folder $folderRoot ($okCount/$total files)!", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Download error: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun handleUsbConnectTap() {
        val adbOn = try {
            Settings.Global.getInt(contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
        } catch (_: Exception) { false }

        if (!adbOn) {
            Toast.makeText(this, "Enable USB Debugging, then tap USB Connect again", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            } catch (_: Exception) {
                try {
                    Toast.makeText(this, "Tap Build Number 7 times to enable Developer Options", Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
                } catch (_: Exception) {}
            }
            return
        }
        startApprovalPairing("http://127.0.0.1:8765", "ip")
    }

    private fun uploadDocumentTree(treeUri: Uri, destPcDir: String) {
        Toast.makeText(this, "Uploading folder to PC...", Toast.LENGTH_SHORT).show()
        ioExecutor.execute {
            val filesToUpload = mutableListOf<Pair<Uri, String>>()
            fun walk(parentDocId: String, prefix: String) {
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
                contentResolver.query(
                    childrenUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
                    null, null, null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val docId = c.getString(0) ?: continue
                        val name = c.getString(1) ?: "file"
                        val mime = c.getString(2) ?: ""
                        val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            walk(docId, rel)
                        } else {
                            val fUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                            filesToUpload.add(fUri to rel)
                        }
                    }
                }
            }
            try {
                val rootId = DocumentsContract.getTreeDocumentId(treeUri)
                val rootName = rootId.substringAfterLast('/').substringAfterLast(':').ifBlank { "UploadedFolder" }
                walk(rootId, rootName)
            } catch (_: Exception) {}

            var ok = 0
            for ((u, rel) in filesToUpload) {
                try {
                    val fname = rel.substringAfterLast('/')
                    val qPath = URLEncoder.encode(destPcDir, "UTF-8")
                    val qName = URLEncoder.encode(fname, "UTF-8")
                    val qRel  = URLEncoder.encode(rel, "UTF-8")
                    val qTok  = URLEncoder.encode(currentPcToken, "UTF-8")
                    val conn = (URL("$currentPcBaseUrl/api/files/upload?path=$qPath&filename=$qName&relpath=$qRel&token=$qTok").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"; doOutput = true; connectTimeout = 8000; readTimeout = 30000
                        setChunkedStreamingMode(262144)
                    }
                    contentResolver.openInputStream(u)?.use { ins ->
                        conn.outputStream.use { outs -> ins.copyTo(outs, 262144) }
                    }
                    if (conn.responseCode in 200..299) ok++
                    conn.disconnect()
                } catch (_: Exception) {}
            }
            runOnUiThread {
                Toast.makeText(this, "Uploaded folder ($ok/${filesToUpload.size} files)!", Toast.LENGTH_LONG).show()
                webView?.evaluateJavascript("loadFiles && loadFiles(curPath, true)", null)
            }
        }
    }

    private fun normalizeBaseUrl(raw: String): String {
        var s = raw.trim().removeSuffix("/")
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://$s"
        return try {
            val u = URL(s)
            val port = if (u.port > 0) u.port else 8765
            "${u.protocol}://${u.host}:$port"
        } catch (_: Exception) {
            if (s.count { it == ':' } < 2) "$s:8765" else s
        }
    }

    private fun handleQrResult(contents: String) {
        if (!contents.startsWith("http://") && !contents.startsWith("https://")) {
            showConnectionFailed("Invalid Syncora QR code")
            return
        }
        startApprovalPairing(normalizeBaseUrl(contents), "qr")
    }

    // ---------------- AUTO-SCAN UDP DISCOVERY ----------------
    private fun scanLanPcs() {
        scanStatusView?.text = "Scanning local Wi-Fi..."
        pcListContainer?.removeAllViews()
        ioExecutor.execute {
            val found = linkedMapOf<String, DiscoveredPC>()
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket().apply { broadcast = true; soTimeout = 1600 }
                val payload = "SYNCORA_DISCOVER".toByteArray(Charsets.UTF_8)
                val targets = mutableSetOf<InetAddress>()
                try { targets.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) {}
                try {
                    val ifaces = NetworkInterface.getNetworkInterfaces()
                    while (ifaces.hasMoreElements()) {
                        val iface = ifaces.nextElement()
                        if (!iface.isUp || iface.isLoopback) continue
                        for (addr in iface.interfaceAddresses) addr.broadcast?.let { targets.add(it) }
                    }
                } catch (_: Exception) {}
                for (target in targets) {
                    try { socket.send(DatagramPacket(payload, payload.size, target, 8767)) } catch (_: Exception) {}
                }
                val buf = ByteArray(1024)
                val endAt = System.currentTimeMillis() + 1800L
                while (System.currentTimeMillis() < endAt) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        socket.receive(pkt)
                        val obj = JSONObject(String(pkt.data, 0, pkt.length, Charsets.UTF_8))
                        if (obj.optString("app") == "Syncora") {
                            val ip = obj.optString("ip", pkt.address.hostAddress ?: "")
                            val port = obj.optInt("port", 8765)
                            val name = obj.optString("name", "Syncora PC")
                            if (ip.isNotBlank()) found["$ip:$port"] = DiscoveredPC(name, ip, port)
                        }
                    } catch (_: Exception) { break }
                }
            } catch (_: Exception) {
            } finally { try { socket?.close() } catch (_: Exception) {} }

            runOnUiThread {
                val list = found.values.toList()
                pcListContainer?.removeAllViews()
                if (list.isEmpty()) {
                    scanStatusView?.text = "No PC found on Wi-Fi"
                } else {
                    scanStatusView?.text = "Tap a PC to pair with 6-digit code"
                    for (pc in list) {
                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            background = roundedBg("#1a2336", 13)
                            setPadding(dp(14), dp(11), dp(14), dp(11))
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
                            text = pc.name; textSize = 14f; setTypeface(null, Typeface.BOLD)
                            setTextColor(Color.parseColor("#f8fafc"))
                        })
                        col.addView(TextView(this).apply {
                            text = pc.ip; textSize = 12f; setTextColor(Color.parseColor("#7e8fa8"))
                        })
                        row.addView(col)
                        row.addView(TextView(this).apply {
                            text = "Pair"; textSize = 12f; setTypeface(null, Typeface.BOLD)
                            setTextColor(Color.parseColor("#38bdf8"))
                            background = roundedBg("#11283d", 9)
                            setPadding(dp(12), dp(5), dp(12), dp(5))
                        })
                        pcListContainer?.addView(row)
                    }
                }
            }
        }
    }

    // ---------------- TELEGRAM-STYLE 6-DIGIT OTP DIALOG (WITH LIVE PC DISMISS DETECTION) ----------------
    private fun startOtpPairing(pc: DiscoveredPC) {
        val baseUrl = "http://${pc.ip}:${pc.port}"
        ioExecutor.execute {
            val req = JSONObject().put("method", "scan").put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}")
            val res = httpPostJson("$baseUrl/api/pair/request", req.toString())
            runOnUiThread {
                val reqId = res?.optString("req_id", "") ?: ""
                if (reqId.isBlank()) showConnectionFailed("Could not reach ${pc.name}\n$lastHttpError")
                else showTelegramOtpDialog(baseUrl, pc.name, reqId)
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
            text = "Enter 6-Digit Code"; textSize = 18f; setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#f8fafc")); gravity = Gravity.CENTER
        })
        container.addView(TextView(this).apply {
            text = "Check the code shown on $pcName"; textSize = 13f
            setTextColor(Color.parseColor("#8b98b2")); gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(18))
        })

        val boxRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val boxes = ArrayList<EditText>(6)
        val errText = TextView(this).apply {
            text = ""; textSize = 12f; setTextColor(Color.parseColor("#f87171"))
            gravity = Gravity.CENTER; setPadding(0, dp(12), 0, 0)
        }

        val dialog = AlertDialog.Builder(this)
            .setView(container)
            .setNegativeButton("Cancel") { _, _ -> otpPolling.set(false) }
            .setOnDismissListener { otpPolling.set(false) }
            .create()

        // Poll PC status while OTP dialog is open -> if PC clicks Dismiss, close & show Connection Failed!
        otpPolling.set(true)
        ioExecutor.execute {
            while (otpPolling.get()) {
                try { Thread.sleep(700) } catch (_: Exception) { break }
                val st = httpGetJson("$baseUrl/api/pair/status?req_id=$reqId")
                val status = st?.optString("status", "") ?: ""
                if (status == "rejected" || status == "not_found") {
                    otpPolling.set(false)
                    runOnUiThread {
                        if (dialog.isShowing) {
                            dialog.dismiss()
                            showConnectionFailed("Connection cancelled on PC")
                        }
                    }
                    break
                } else if (status == "approved") {
                    otpPolling.set(false)
                    break
                }
            }
        }

        fun setBoxBorders(strokeColor: String) {
            for (b in boxes) b.background = roundedBg("#0c101a", 12, strokeColor, 2)
        }

        fun submitIfComplete() {
            val code = boxes.joinToString("") { it.text.toString().trim() }
            if (code.length != 6) return
            ioExecutor.execute {
                val payload = JSONObject().put("req_id", reqId).put("code", code).toString()
                val res = httpPostJson("$baseUrl/api/pair/verify-otp", payload)
                runOnUiThread {
                    if (res != null && res.optBoolean("ok", false)) {
                        otpPolling.set(false)
                        val token = res.optString("token", "")
                        dialog.dismiss()
                        openCompanionWebView(baseUrl, token)
                    } else {
                        setBoxBorders("#ef4444")
                        errText.text = "Incorrect code — try again"
                        ObjectAnimator.ofFloat(boxRow, "translationX", 0f, -22f, 22f, -16f, 16f, -8f, 8f, 0f)
                            .apply { duration = 420; start() }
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
                gravity = Gravity.CENTER; textSize = 20f; setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#f8fafc"))
                background = roundedBg("#0c101a", 12, "#2a3750", 2)
                filters = arrayOf(InputFilter.LengthFilter(1))
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(52)).apply {
                    marginStart = dp(4); marginEnd = dp(4)
                }
            }
            et.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if ((s?.length ?: 0) == 1) {
                        et.background = roundedBg("#0c101a", 12, "#38bdf8", 2)
                        if (i < 5) boxes[i + 1].requestFocus() else submitIfComplete()
                    }
                }
            })
            et.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DEL && event.action == KeyEvent.ACTION_DOWN && et.text.isEmpty() && i > 0) {
                    boxes[i - 1].requestFocus(); boxes[i - 1].setText(""); true
                } else false
            }
            boxes.add(et); boxRow.addView(et)
        }
        container.addView(boxRow); container.addView(errText)
        dialog.show()
        boxes.firstOrNull()?.requestFocus()
    }

    // ---------------- MANUAL IP / QR APPROVAL ----------------
    private fun startApprovalPairing(baseUrl: String, method: String) {
        activePolling.set(true)
        pendingDialog?.dismiss()
        pendingDialog = AlertDialog.Builder(this)
            .setTitle("Waiting for PC")
            .setMessage("Click Connect on your PC Dashboard to approve...")
            .setCancelable(true)
            .setNegativeButton("Cancel") { _, _ -> activePolling.set(false) }
            .setOnCancelListener { activePolling.set(false) }
            .create()
        pendingDialog?.show()

        ioExecutor.execute {
            val req = JSONObject().put("method", method).put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}")
            val res = httpPostJson("$baseUrl/api/pair/request", req.toString())
            val reqId = res?.optString("req_id", "") ?: ""
            if (reqId.isBlank()) {
                runOnUiThread { pendingDialog?.dismiss(); showConnectionFailed("Could not reach PC at $baseUrl\n$lastHttpError") }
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
                    runOnUiThread { pendingDialog?.dismiss(); openCompanionWebView(baseUrl, token) }
                    return@execute
                } else if (status == "rejected" || status == "not_found") {
                    activePolling.set(false)
                    runOnUiThread { pendingDialog?.dismiss(); showConnectionFailed("Connection cancelled on PC") }
                    return@execute
                }
            }
            if (activePolling.getAndSet(false)) {
                runOnUiThread { pendingDialog?.dismiss(); showConnectionFailed("Connection timed out") }
            }
        }
    }

    // ---------------- SHARE-TO-SYNCORA UPLOAD PICKER ----------------
    private fun showShareUploadPicker(uris: List<Uri>) {
        val prefs = getSharedPreferences("syncora", MODE_PRIVATE)
        val baseUrl = currentPcBaseUrl.ifBlank { prefs.getString("last_pc_base_url", "") ?: "" }
        val token = currentPcToken.ifBlank { prefs.getString("last_pc_token", "") ?: "" }
        if (baseUrl.isBlank() || token.isBlank()) {
            Toast.makeText(this, "Connect to your PC in Syncora first", Toast.LENGTH_LONG).show()
            return
        }
        var browsePath = ""
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(10))
            setBackgroundColor(Color.parseColor("#131926"))
        }
        val pathLbl = TextView(this).apply {
            text = "PC Drives"; textSize = 13f; setTextColor(Color.parseColor("#38bdf8"))
            setPadding(0, 0, 0, dp(10))
        }
        val folderList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sc = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(240))
            addView(folderList)
        }
        layout.addView(pathLbl); layout.addView(sc)

        val dlg = AlertDialog.Builder(this)
            .setTitle("Upload ${uris.size} file(s) to PC")
            .setView(layout)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Upload Here") { _, _ ->
                if (browsePath.isBlank()) {
                    Toast.makeText(this, "Select a PC drive/folder first", Toast.LENGTH_SHORT).show()
                } else {
                    uploadSharedUris(baseUrl, token, browsePath, uris)
                }
            }
            .create()

        fun loadDir(p: String) {
            ioExecutor.execute {
                val enc = URLEncoder.encode(p, "UTF-8")
                val encT = URLEncoder.encode(token, "UTF-8")
                val data = httpGetJson("$baseUrl/api/files/list?path=$enc&token=$encT")
                runOnUiThread {
                    if (data == null || !data.optBoolean("enabled", false)) {
                        pathLbl.text = "Enable PC File Access on PC Dashboard"
                        return@runOnUiThread
                    }
                    browsePath = data.optString("path", "")
                    val parent = data.optString("parent", "")
                    pathLbl.text = browsePath.ifBlank { "PC Drives" }
                    folderList.removeAllViews()
                    if (browsePath.isNotBlank()) {
                        folderList.addView(TextView(this).apply {
                            text = "‹ .. (Up)"; textSize = 14f; setTextColor(Color.parseColor("#94a3b8"))
                            setPadding(dp(8), dp(10), dp(8), dp(10))
                            setOnClickListener { loadDir(parent) }
                        })
                    }
                    val arr = data.optJSONArray("items")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val it = arr.getJSONObject(i)
                            if (!it.optBoolean("is_dir", false)) continue
                            val nm = it.optString("name")
                            val pt = it.optString("path")
                            folderList.addView(TextView(this).apply {
                                text = "📁  $nm"; textSize = 14f; setTextColor(Color.parseColor("#f8fafc"))
                                setPadding(dp(8), dp(10), dp(8), dp(10))
                                setOnClickListener { loadDir(pt) }
                            })
                        }
                    }
                }
            }
        }
        dlg.show()
        loadDir("")
    }

    private fun uploadSharedUris(baseUrl: String, token: String, destDir: String, uris: List<Uri>) {
        Toast.makeText(this, "Uploading ${uris.size} file(s) to PC...", Toast.LENGTH_SHORT).show()
        ioExecutor.execute {
            var okCount = 0
            for (u in uris) {
                try {
                    val name = queryFileName(u)
                    val qPath = URLEncoder.encode(destDir, "UTF-8")
                    val qName = URLEncoder.encode(name, "UTF-8")
                    val qTok = URLEncoder.encode(token, "UTF-8")
                    val conn = (URL("$baseUrl/api/files/upload?path=$qPath&filename=$qName&token=$qTok").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"; doOutput = true; connectTimeout = 8000; readTimeout = 30000
                        setChunkedStreamingMode(16384)
                    }
                    contentResolver.openInputStream(u)?.use { ins ->
                        conn.outputStream.use { outs -> ins.copyTo(outs, 16384) }
                    }
                    if (conn.responseCode in 200..299) okCount++
                    conn.disconnect()
                } catch (_: Exception) {}
            }
            runOnUiThread {
                Toast.makeText(this, "Uploaded $okCount/${uris.size} file(s) to PC!", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun queryFileName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) return c.getString(idx) ?: "shared_file"
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "shared_file"
    }

    private fun showConnectionFailed(reason: String) {
        AlertDialog.Builder(this)
            .setTitle("Connection Failed")
            .setMessage(reason)
            .setPositiveButton("OK", null)
            .show()
    }

    @Volatile private var lastHttpError: String = ""

    private fun httpPostJson(urlStr: String, jsonBody: String): JSONObject? {
        return try {
            val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8)
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 6000
                readTimeout = 6000
                doOutput = true
                useCaches = false
                setFixedLengthStreamingMode(bodyBytes.size)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Connection", "close")
            }
            conn.outputStream.use { it.write(bodyBytes) }
            val code = conn.responseCode
            val stream = (if (code in 200..299) conn.inputStream else conn.errorStream)
            val text = if (stream != null) BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() } else ""
            conn.disconnect()
            if (text.isBlank()) { lastHttpError = "Empty HTTP $code"; return null }
            val trimmed = text.trim()
            if (!trimmed.startsWith("{")) {
                lastHttpError = "HTTP $code: ${trimmed.take(140)}"
                return null
            }
            val obj = JSONObject(trimmed)
            if (obj.has("error") && !obj.has("req_id") && !obj.optBoolean("ok", false)) {
                lastHttpError = obj.optString("error")
                return null
            }
            lastHttpError = ""
            obj
        } catch (e: Exception) {
            lastHttpError = "${e.javaClass.simpleName}: ${e.message ?: "error"}"
            null
        }
    }

    private fun httpGetJson(urlStr: String): JSONObject? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 6000
                useCaches = false
                setRequestProperty("Connection", "close")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = if (stream != null) BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() } else ""
            conn.disconnect()
            if (text.isBlank()) null else JSONObject(text)
        } catch (_: Exception) { null }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openCompanionWebView(baseUrl: String, token: String) {
        stopInlineQrScanner()
        currentPcBaseUrl = baseUrl
        currentPcToken = token
        getSharedPreferences("syncora", MODE_PRIVATE).edit()
            .putString("last_pc_base_url", baseUrl)
            .putString("last_pc_token", token)
            .apply()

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
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    fileChooserCallback?.onReceiveValue(null)
                    fileChooserCallback = filePathCallback
                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    filePickerLauncher.launch(Intent.createChooser(intent, "Select file(s) to upload"))
                    return true
                }
            }
            setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                try {
                    val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                    val req = DownloadManager.Request(Uri.parse(url)).apply {
                        setTitle(fileName)
                        setDescription("Downloading from Syncora PC")
                        setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Syncora/$fileName")
                    }
                    val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    dm.enqueue(req)
                    Toast.makeText(this@MainActivity, "Downloading $fileName to Downloads/Syncora", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Download error: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
            loadUrl("$baseUrl/?token=$token")
        }
        webView = wv
        setContentView(wv)
    }
}
