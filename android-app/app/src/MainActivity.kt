package com.syncora.app

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Syncora — Native Android Companion (Phase 3)
 * Dark navy/slate + cyan/indigo theme matching Syncora PC Dashboard.
 * Starts SyncoraBridgeService (Phone Storage Server) and loads the Syncora
 * companion interface with window.SyncoraNative injected.
 */
class MainActivity : AppCompatActivity() {

    private var webView: WebView? = null

    inner class SyncoraNativeBridge {
        @JavascriptInterface fun getPhoneServerUrl(): String = SyncoraBridgeService.serverUrl
        @JavascriptInterface fun getPhoneServerToken(): String = SyncoraBridgeService.currentToken
        @JavascriptInterface fun getDeviceName(): String = "${Build.MANUFACTURER} ${Build.MODEL}"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#070b14")
        window.navigationBarColor = Color.parseColor("#0f172a")

        startBridgeService()

        // If launched via QR deep link (http://<PC_IP>:8765/?token=...), connect directly
        val deepUrl = intent?.dataString
        if (!deepUrl.isNullOrBlank() && deepUrl.startsWith("http")) {
            openCompanionWebView(deepUrl)
        } else {
            showDarkLauncher()
        }
    }

    private fun startBridgeService() {
        val svcIntent = Intent(this, SyncoraBridgeService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svcIntent)
        } else {
            startService(svcIntent)
        }
    }

    private fun showDarkLauncher() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(64, 64, 64, 64)
            setBackgroundColor(Color.parseColor("#070b14"))
        }

        val title = TextView(this).apply {
            text = "Syncora"
            textSize = 32f
            setTextColor(Color.parseColor("#38bdf8"))
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "Phone ↔ PC Super Companion\nEnter your PC URL (from Syncora Dashboard)"
            textSize = 14f
            setTextColor(Color.parseColor("#94a3b8"))
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 36)
        }

        val prefs = getSharedPreferences("syncora", MODE_PRIVATE)
        val urlInput = EditText(this).apply {
            hint = "http://192.168.1.10:8765/"
            setText(prefs.getString("last_pc_url", "http://192.168."))
            setTextColor(Color.parseColor("#f1f5f9"))
            setHintTextColor(Color.parseColor("#64748b"))
            setBackgroundColor(Color.parseColor("#0f172a"))
            setPadding(32, 28, 32, 28)
        }

        val connectBtn = Button(this).apply {
            text = "Connect to PC"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#06b6d4"))
            setOnClickListener {
                val url = urlInput.text.toString().trim()
                if (url.startsWith("http")) {
                    prefs.edit().putString("last_pc_url", url).apply()
                    openCompanionWebView(url)
                }
            }
        }

        val permBtn = Button(this).apply {
            text = "Allow All Phone Storage Access (For PC Explorer)"
            setTextColor(Color.parseColor("#38bdf8"))
            setBackgroundColor(Color.parseColor("#162033"))
            setOnClickListener { requestAllFilesAccess() }
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(urlInput)
        root.addView(connectBtn)
        root.addView(permBtn)
        setContentView(root)
    }

    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openCompanionWebView(url: String) {
        val wv = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#070b14"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = true
            addJavascriptInterface(SyncoraNativeBridge(), "SyncoraNative")
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            loadUrl(url)
        }
        webView = wv
        setContentView(wv)
    }
}
