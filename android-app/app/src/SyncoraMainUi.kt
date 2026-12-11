package com.syncora.app

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.MediaController
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Syncora v2.1 — 100% Native Kotlin Dark Material UI (ZERO HTML / ZERO WebView!)
 * 4 Tabs: Control | PC Files | Screen | Settings
 */
class SyncoraMainUi(
    private val activity: AppCompatActivity,
    private val baseUrl: String,
    private val token: String,
    private val onDownload: (pcPath: String, name: String, isDir: Boolean) -> Unit,
    private val onUploadFolder: (destPcDir: String) -> Unit,
    private val onCamLens: (facing: String, enabled: Boolean) -> Unit,
    private val onMicToggle: (enabled: Boolean) -> Unit,
    private val onMirrorToggle: (enabled: Boolean) -> Unit,
    private val onRequestAllFiles: () -> Unit,
    private val onDisconnect: () -> Unit
) {
    private val io = Executors.newCachedThreadPool()
    private val dp get() = activity.resources.displayMetrics.density
    private fun Int.dp(): Int = (this * dp).toInt()

    private var wsClient: SyncoraWsClient? = null
    private var activeTab = 0
    private var isFullscreen = false
    private var monitorCount = 1
    private var currentMonitor = 1

    // File browser state
    private var currentPath = ""
    private var parentPath: String? = null
    private var showHidden = false
    private val fileItems = mutableListOf<JSONObject>()
    private var fileAdapter: BaseAdapter? = null
    private var pathTv: TextView? = null
    private var filesStatusTv: TextView? = null

    // Native Music Player (mutually exclusive with Video Player!)
    private var musicPlayer: MediaPlayer? = null
    private var musicBar: LinearLayout? = null
    private var musicTitleTv: TextView? = null
    private var musicPlayBtn: Button? = null
    private var musicPlaying = false

    // UI references
    private var statusBadge: TextView? = null
    private var screenView: NativeScreenTouchView? = null
    private var monBtn: Button? = null
    private var touchBtn: Button? = null
    private var leftHoldActive = false
    private var camFrontOn = false
    private var camBackOn = false
    private var micOn = false
    private var mirrorOn = false

    private val tabContainers = arrayOfNulls<View>(4)
    private val navButtons = arrayOfNulls<Button>(4)
    private var topBar: LinearLayout? = null
    private var bottomNav: LinearLayout? = null

    private fun pillBg(fillHex: String, strokeHex: String? = null, radiusDp: Int = 12): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = radiusDp.dp().toFloat()
            if (strokeHex != null) setStroke(1.dp(), Color.parseColor(strokeHex))
        }
    }

    private fun makeBtn(label: String, fill: String = "#1E293B", textHex: String = "#F8FAFC", stroke: String? = "#334155", onClick: () -> Unit): Button {
        return Button(activity).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor(textHex))
            textSize = 13f
            background = pillBg(fill, stroke, 10)
            setPadding(10.dp(), 6.dp(), 10.dp(), 6.dp())
            minHeight = 38.dp()
            minimumHeight = 38.dp()
            minWidth = 0
            minimumWidth = 0
            setOnClickListener { onClick() }
        }
    }

    fun buildView(): View {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        // Top App Bar
        topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(14.dp(), 10.dp(), 14.dp(), 10.dp())
        }
        val titleTv = TextView(activity).apply {
            text = "Syncora"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusBadge = TextView(activity).apply {
            text = "Connecting..."
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12f
            background = pillBg("#1E293B", "#334155", 16)
            setPadding(10.dp(), 4.dp(), 10.dp(), 4.dp())
        }
        topBar!!.addView(titleTv)
        topBar!!.addView(statusBadge)
        root.addView(topBar)

        // Content Frame
        val frame = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        tabContainers[0] = buildControlTab()
        tabContainers[1] = buildFilesTab()
        tabContainers[2] = buildScreenTab()
        tabContainers[3] = buildSettingsTab()
        tabContainers.forEachIndexed { idx, v ->
            if (v != null) {
                v.visibility = if (idx == 0) View.VISIBLE else View.GONE
                frame.addView(v)
            }
        }
        root.addView(frame)

        // Bottom Navigation Bar
        bottomNav = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(6.dp(), 6.dp(), 6.dp(), 8.dp())
        }
        val labels = arrayOf("Control", "PC Files", "Screen", "Settings")
        labels.forEachIndexed { idx, lbl ->
            val b = makeBtn(lbl, "#0F172A", "#94A3B8", null) { selectTab(idx) }.apply {
                layoutParams = LinearLayout.LayoutParams(0, 42.dp(), 1f).apply {
                    setMargins(3.dp(), 0, 3.dp(), 0)
                }
            }
            navButtons[idx] = b
            bottomNav!!.addView(b)
        }
        root.addView(bottomNav)

        selectTab(0)
        startConnection()
        return root
    }

    private fun selectTab(idx: Int) {
        activeTab = idx
        tabContainers.forEachIndexed { i, v -> v?.visibility = if (i == idx) View.VISIBLE else View.GONE }
        navButtons.forEachIndexed { i, b ->
            if (i == idx) {
                b?.background = pillBg("#0284C7", null, 10)
                b?.setTextColor(Color.WHITE)
            } else {
                b?.background = pillBg("#0F172A", null, 10)
                b?.setTextColor(Color.parseColor("#94A3B8"))
            }
        }
        if (idx == 1 && fileItems.isEmpty()) loadFiles(currentPath)
        if (idx == 2) {
            fetchMonitors()
            wsClient?.startScreenStream(currentMonitor, 1280, 65)
        } else {
            wsClient?.stopScreenStream()
            if (isFullscreen) toggleFullscreen(false)
        }
    }

    // ==================== TAB 1: NATIVE CONTROL ====================
    private fun buildControlTab(): View {
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
        }

        // Clean Native Media & Volume Bar (NO ugly emojis!)
        val mediaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 8.dp()
            }
        }
        val mediaSpecs = listOf(
            "Vol -" to "vol_down",
            "Mute" to "vol_mute",
            "Vol +" to "vol_up",
            "Prev" to "media_prev",
            "Play" to "media_play",
            "Next" to "media_next"
        )
        mediaSpecs.forEach { (lbl, key) ->
            val b = makeBtn(lbl, "#1E293B", "#E2E8F0", "#334155") { wsClient?.sendKey(key) }.apply {
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(0, 36.dp(), 1f).apply { setMargins(2.dp(), 0, 2.dp(), 0) }
            }
            mediaRow.addView(b)
        }
        col.addView(mediaRow)

        // 60fps Native Trackpad
        val tp = NativeTrackpadView(activity) { wsClient }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                bottomMargin = 8.dp()
            }
        }
        col.addView(tp)

        // Left / Hold / Right Mouse Buttons
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 8.dp()
            }
        }
        val leftB = makeBtn("Left Click", "#1E293B", "#F8FAFC", "#334155") { wsClient?.sendMouseBtn("left", "click") }.apply {
            layoutParams = LinearLayout.LayoutParams(0, 44.dp(), 1f).apply { rightMargin = 4.dp() }
        }
        lateinit var holdB: Button
        holdB = makeBtn("Hold Drag", "#1E293B", "#38BDF8", "#334155") {
            leftHoldActive = !leftHoldActive
            wsClient?.sendMouseBtn("left", if (leftHoldActive) "down" else "up")
            holdB.background = pillBg(if (leftHoldActive) "#0284C7" else "#1E293B", "#334155", 10)
            holdB.setTextColor(if (leftHoldActive) Color.WHITE else Color.parseColor("#38BDF8"))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, 44.dp(), 0.9f).apply { setMargins(2.dp(), 0, 2.dp(), 0) }
        }
        val rightB = makeBtn("Right Click", "#1E293B", "#F8FAFC", "#334155") { wsClient?.sendMouseBtn("right", "click") }.apply {
            layoutParams = LinearLayout.LayoutParams(0, 44.dp(), 1f).apply { leftMargin = 4.dp() }
        }
        btnRow.addView(leftB); btnRow.addView(holdB); btnRow.addView(rightB)
        col.addView(btnRow)

        // Native Keyboard & Hindi/English Voice Input Row
        val kbdRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 8.dp()
            }
        }
        val inputEt = EditText(activity).apply {
            hint = "Type or use Voice keyboard (Hindi/Eng)..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 14f
            background = pillBg("#111827", "#334155", 10)
            setPadding(12.dp(), 8.dp(), 12.dp(), 8.dp())
            layoutParams = LinearLayout.LayoutParams(0, 42.dp(), 1f).apply { rightMargin = 6.dp() }
        }
        val sendB = makeBtn("Send", "#0284C7", "#FFFFFF", null) {
            val txt = inputEt.text.toString()
            if (txt.isNotEmpty()) {
                wsClient?.sendTypeText(txt)
                inputEt.setText("")
            }
        }.apply { layoutParams = LinearLayout.LayoutParams(68.dp(), 42.dp()) }
        kbdRow.addView(inputEt); kbdRow.addView(sendB)
        col.addView(kbdRow)

        // Quick Shortcuts Scroll Row
        val scScroll = HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false }
        val scRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val shortcuts = listOf(
            "Enter" to { wsClient?.sendKey("enter") },
            "Bksp" to { wsClient?.sendKey("backspace") },
            "Esc" to { wsClient?.sendKey("esc") },
            "Win" to { wsClient?.sendKey("win") },
            "Alt+Tab" to { wsClient?.sendHotkey("alt", "tab") },
            "Copy" to { wsClient?.sendHotkey("ctrl", "c") },
            "Paste" to { wsClient?.sendHotkey("ctrl", "v") },
            "Send Clip" to { sendPhoneClipboard() },
            "Tab" to { wsClient?.sendKey("tab") }
        )
        shortcuts.forEach { (lbl, fn) ->
            val b = makeBtn(lbl, "#1E293B", "#CBD5E1", "#334155") { fn() }.apply {
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 36.dp()).apply { rightMargin = 6.dp() }
            }
            scRow.addView(b)
        }
        scScroll.addView(scRow)
        col.addView(scScroll)

        return col
    }

    // ==================== TAB 2: NATIVE PC FILES ====================
    private fun buildFilesTab(): View {
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(10.dp(), 8.dp(), 10.dp(), 8.dp())
        }

        // Android 11+ All Files Access Banner
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            val banner = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillBg("#1E293B", "#38BDF8", 10)
                setPadding(10.dp(), 8.dp(), 10.dp(), 8.dp())
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = 8.dp()
                }
            }
            banner.addView(TextView(activity).apply {
                text = "Allow All Files Access for PC Explorer"
                setTextColor(Color.parseColor("#E2E8F0"))
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            banner.addView(makeBtn("Allow", "#0284C7", "#FFFFFF", null) { onRequestAllFiles() })
            col.addView(banner)
        }

        // Path & Action Bar
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 6.dp()
            }
        }
        val upBtn = makeBtn("Up", "#1E293B", "#38BDF8", "#334155") {
            val p = parentPath
            if (p != null) loadFiles(p) else loadFiles("")
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 36.dp()).apply { rightMargin = 6.dp() } }
        pathTv = TextView(activity).apply {
            text = "PC Drives"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13f
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val hiddenCb = CheckBox(activity).apply {
            text = "Hidden"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12f
            isChecked = false
            setOnCheckedChangeListener { _, checked ->
                showHidden = checked
                loadFiles(currentPath)
            }
        }
        val refBtn = makeBtn("Refresh", "#1E293B", "#E2E8F0", "#334155") { loadFiles(currentPath) }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 36.dp()).apply { leftMargin = 4.dp() }
        }
        bar.addView(upBtn); bar.addView(pathTv); bar.addView(hiddenCb); bar.addView(refBtn)
        col.addView(bar)

        // Upload & New Folder Bar
        val actRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 6.dp()
            }
        }
        actRow.addView(makeBtn("Upload Folder", "#0284C7", "#FFFFFF", null) { onUploadFolder(currentPath) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, 36.dp(), 1f).apply { rightMargin = 6.dp() }
        })
        actRow.addView(makeBtn("New Folder", "#1E293B", "#E2E8F0", "#334155") { promptNewFolder() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, 36.dp(), 1f)
        })
        col.addView(actRow)

        filesStatusTv = TextView(activity).apply {
            setTextColor(Color.parseColor("#F59E0B"))
            textSize = 12.5f
            visibility = View.GONE
            setPadding(4.dp(), 4.dp(), 4.dp(), 6.dp())
        }
        col.addView(filesStatusTv)

        // File ListView
        val lv = ListView(activity).apply {
            divider = null
            dividerHeight = 6.dp()
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        fileAdapter = object : BaseAdapter() {
            override fun getCount() = fileItems.size
            override fun getItem(p: Int) = fileItems[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(pos: Int, convertView: View?, parent: ViewGroup?): View {
                val it = fileItems[pos]
                val isDir = it.optBoolean("is_dir", false)
                val name = it.optString("name", "")
                val kind = it.optString("kind", if (isDir) "folder" else "file")
                val size = it.optLong("size", 0L)

                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = pillBg("#131C31", "#1E293B", 10)
                    setPadding(12.dp(), 10.dp(), 10.dp(), 10.dp())
                }
                val badge = TextView(activity).apply {
                    text = when (kind) {
                        "drive" -> "DRV"
                        "folder" -> "DIR"
                        "video" -> "VID"
                        "audio" -> "AUD"
                        "image" -> "IMG"
                        "text" -> "TXT"
                        else -> "FILE"
                    }
                    setTextColor(if (isDir) Color.parseColor("#38BDF8") else Color.parseColor("#A78BFA"))
                    textSize = 10.5f
                    setTypeface(null, Typeface.BOLD)
                    background = pillBg("#0F172A", "#334155", 6)
                    setPadding(6.dp(), 4.dp(), 6.dp(), 4.dp())
                    layoutParams = LinearLayout.LayoutParams(44.dp(), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = 10.dp() }
                    gravity = Gravity.CENTER
                }
                val infoCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                infoCol.addView(TextView(activity).apply {
                    text = name
                    setTextColor(Color.parseColor("#F1F5F9"))
                    textSize = 14f
                    maxLines = 1
                })
                if (!isDir) {
                    infoCol.addView(TextView(activity).apply {
                        text = formatBytes(size)
                        setTextColor(Color.parseColor("#64748B"))
                        textSize = 11.5f
                    })
                }
                val dlBtn = makeBtn("Save", "#1E293B", "#38BDF8", "#334155") {
                    onDownload(it.optString("path"), name, isDir)
                }.apply {
                    textSize = 11.5f
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 34.dp())
                }
                row.addView(badge); row.addView(infoCol)
                if (kind != "drive") row.addView(dlBtn)
                return row
            }
        }
        lv.adapter = fileAdapter
        lv.setOnItemClickListener { _, _, pos, _ ->
            val it = fileItems[pos]
            val p = it.optString("path")
            val nm = it.optString("name")
            val kind = it.optString("kind")
            if (it.optBoolean("is_dir")) {
                loadFiles(p)
            } else {
                when (kind) {
                    "audio" -> playMusic(p, nm)
                    "video" -> openNativeVideo(p, nm)
                    "image" -> openNativeImage(p, nm)
                    "text" -> openNativeText(p, nm)
                    else -> onDownload(p, nm, false)
                }
            }
        }
        lv.setOnItemLongClickListener { _, _, pos, _ ->
            val it = fileItems[pos]
            if (it.optString("kind") != "drive") showItemMenu(it)
            true
        }
        col.addView(lv)

        // Sticky Native Mini Music Player Bar (auto-pauses when Video opens!)
        musicBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg("#1E293B", "#38BDF8", 10)
            setPadding(10.dp(), 6.dp(), 10.dp(), 6.dp())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 6.dp()
            }
        }
        musicTitleTv = TextView(activity).apply {
            setTextColor(Color.WHITE)
            textSize = 12.5f
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        musicPlayBtn = makeBtn("Pause", "#0284C7", "#FFFFFF", null) {
            val mp = musicPlayer ?: return@makeBtn
            if (mp.isPlaying) { mp.pause(); musicPlaying = false; musicPlayBtn?.text = "Play" }
            else { mp.start(); musicPlaying = true; musicPlayBtn?.text = "Pause" }
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 34.dp()).apply { rightMargin = 4.dp() } }
        val stopMusicBtn = makeBtn("Stop", "#EF4444", "#FFFFFF", null) { stopMusic() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 34.dp())
        }
        musicBar!!.addView(musicTitleTv); musicBar!!.addView(musicPlayBtn); musicBar!!.addView(stopMusicBtn)
        col.addView(musicBar)

        return col
    }

    // ==================== TAB 3: NATIVE PC SCREEN ====================
    private fun buildScreenTab(): View {
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#020617"))
        }
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(8.dp(), 6.dp(), 8.dp(), 6.dp())
        }
        monBtn = makeBtn("Display 1", "#1E293B", "#38BDF8", "#334155") {
            currentMonitor = if (currentMonitor >= monitorCount) 1 else currentMonitor + 1
            monBtn?.text = "Display $currentMonitor"
            screenView?.activeMonitor = currentMonitor
            wsClient?.startScreenStream(currentMonitor, 1280, 65)
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 36.dp()).apply { rightMargin = 6.dp() } }

        touchBtn = makeBtn("Touch: ON", "#10B981", "#FFFFFF", null) {
            val sv = screenView ?: return@makeBtn
            sv.touchEnabled = !sv.touchEnabled
            touchBtn?.text = if (sv.touchEnabled) "Touch: ON" else "Touch: OFF"
            touchBtn?.background = pillBg(if (sv.touchEnabled) "#10B981" else "#475569", null, 10)
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 36.dp()).apply { rightMargin = 6.dp() } }

        val fsBtn = makeBtn("Fullscreen", "#1E293B", "#F8FAFC", "#334155") { toggleFullscreen(!isFullscreen) }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 36.dp()).apply { rightMargin = 6.dp() }
        }
        val kbdBtn = makeBtn("Type", "#1E293B", "#F8FAFC", "#334155") { promptQuickType() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 36.dp())
        }
        bar.addView(monBtn); bar.addView(touchBtn); bar.addView(fsBtn); bar.addView(kbdBtn)
        col.addView(bar)

        screenView = NativeScreenTouchView(activity) { wsClient }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        col.addView(screenView)
        return col
    }

    // ==================== TAB 4: NATIVE SETTINGS & STREAMING ====================
    private fun buildSettingsTab(): View {
        val scroll = ScrollView(activity)
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14.dp(), 14.dp(), 14.dp(), 14.dp())
        }

        fun addCard(title: String, desc: String, vararg buttons: View) {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = pillBg("#131C31", "#1E293B", 14)
                setPadding(14.dp(), 12.dp(), 14.dp(), 12.dp())
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = 12.dp()
                }
            }
            card.addView(TextView(activity).apply {
                text = title; setTextColor(Color.WHITE); textSize = 15f; setTypeface(null, Typeface.BOLD)
            })
            card.addView(TextView(activity).apply {
                text = desc; setTextColor(Color.parseColor("#94A3B8")); textSize = 12.5f
                setPadding(0, 2.dp(), 0, 10.dp())
            })
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            buttons.forEachIndexed { i, b ->
                b.layoutParams = LinearLayout.LayoutParams(0, 42.dp(), 1f).apply { if (i > 0) leftMargin = 8.dp() }
                row.addView(b)
            }
            card.addView(row)
            col.addView(card)
        }

        lateinit var fBtn: Button
        lateinit var bBtn: Button
        fBtn = makeBtn("Front Cam: OFF", "#1E293B", "#F8FAFC", "#334155") {
            camFrontOn = !camFrontOn
            onCamLens("front", camFrontOn)
            fBtn.text = if (camFrontOn) "Front Cam: ON" else "Front Cam: OFF"
            fBtn.background = pillBg(if (camFrontOn) "#10B981" else "#1E293B", "#334155", 10)
        }
        bBtn = makeBtn("Back Cam: OFF", "#1E293B", "#F8FAFC", "#334155") {
            camBackOn = !camBackOn
            onCamLens("back", camBackOn)
            bBtn.text = if (camBackOn) "Back Cam: ON" else "Back Cam: OFF"
            bBtn.background = pillBg(if (camBackOn) "#10B981" else "#1E293B", "#334155", 10)
        }
        addCard("Phone Webcam -> PC", "Stream Front or Back camera to Syncora Virtual Cam on PC", fBtn, bBtn)

        lateinit var mBtn: Button
        mBtn = makeBtn("Virtual Mic: OFF", "#1E293B", "#F8FAFC", "#334155") {
            micOn = !micOn
            onMicToggle(micOn)
            mBtn.text = if (micOn) "Virtual Mic: ON" else "Virtual Mic: OFF"
            mBtn.background = pillBg(if (micOn) "#10B981" else "#1E293B", "#334155", 10)
        }
        addCard("Phone Mic -> PC Virtual Mic", "Routes silently to VB-Cable Input with noise gate & gain", mBtn)

        lateinit var mirBtn: Button
        mirBtn = makeBtn("Phone Mirror: OFF", "#1E293B", "#F8FAFC", "#334155") {
            mirrorOn = !mirrorOn
            onMirrorToggle(mirrorOn)
            mirBtn.text = if (mirrorOn) "Phone Mirror: ON" else "Phone Mirror: OFF"
            mirBtn.background = pillBg(if (mirrorOn) "#0284C7" else "#1E293B", "#334155", 10)
        }
        addCard("Phone Screen Mirror -> PC", "Mirror phone display & internal audio to PC Dashboard (auto-landscape)", mirBtn)

        val permBtn = makeBtn("Open All Files Access Setting", "#1E293B", "#38BDF8", "#334155") { onRequestAllFiles() }
        addCard("PC File Explorer Permission (Android 11+)", "Required so Windows File Explorer can read phone storage", permBtn)

        col.addView(makeBtn("Disconnect from PC", "#EF4444", "#FFFFFF", null) {
            destroy()
            onDisconnect()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 46.dp()).apply { topMargin = 8.dp() }
        })

        scroll.addView(col)
        return scroll
    }

    // ==================== NATIVE MEDIA (MUTUALLY EXCLUSIVE MUSIC & VIDEO) ====================
    private fun stopMusic() {
        try {
            musicPlayer?.stop()
            musicPlayer?.release()
        } catch (_: Exception) {}
        musicPlayer = null
        musicPlaying = false
        musicBar?.visibility = View.GONE
    }

    private fun playMusic(pcPath: String, name: String) {
        stopMusic()
        val url = "$baseUrl/api/files/stream?path=${URLEncoder.encode(pcPath, "UTF-8")}&token=${URLEncoder.encode(token, "UTF-8")}"
        musicTitleTv?.text = name
        musicPlayBtn?.text = "..."
        musicBar?.visibility = View.VISIBLE
        io.execute {
            try {
                val mp = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).setUsage(AudioAttributes.USAGE_MEDIA).build())
                    setDataSource(url)
                    setOnPreparedListener {
                        it.start()
                        activity.runOnUiThread {
                            musicPlaying = true
                            musicPlayBtn?.text = "Pause"
                        }
                    }
                    setOnCompletionListener { activity.runOnUiThread { stopMusic() } }
                    prepareAsync()
                }
                musicPlayer = mp
            } catch (e: Exception) {
                activity.runOnUiThread {
                    stopMusic()
                    Toast.makeText(activity, "Audio error: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun openNativeVideo(pcPath: String, name: String) {
        // FIX: Automatically pause background Music Player before playing Video!
        if (musicPlayer?.isPlaying == true) {
            musicPlayer?.pause()
            musicPlaying = false
            musicPlayBtn?.text = "Play"
        }
        val url = "$baseUrl/api/files/stream?path=${URLEncoder.encode(pcPath, "UTF-8")}&token=${URLEncoder.encode(token, "UTF-8")}"
        val vv = VideoView(activity).apply {
            setVideoURI(Uri.parse(url))
            val mc = MediaController(activity)
            mc.setAnchorView(this)
            setMediaController(mc)
            setOnPreparedListener { start() }
        }
        AlertDialog.Builder(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            .setTitle(name)
            .setView(vv)
            .setOnDismissListener { try { vv.stopPlayback() } catch (_: Exception) {} }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openNativeImage(pcPath: String, name: String) {
        val url = "$baseUrl/api/files/stream?path=${URLEncoder.encode(pcPath, "UTF-8")}&token=${URLEncoder.encode(token, "UTF-8")}"
        val iv = ImageView(activity).apply {
            setBackgroundColor(Color.BLACK)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(8.dp(), 8.dp(), 8.dp(), 8.dp())
        }
        val dlg = AlertDialog.Builder(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            .setTitle(name).setView(iv).setNegativeButton("Close", null).show()
        io.execute {
            try {
                val bmp = URL(url).openStream().use { BitmapFactory.decodeStream(it) }
                if (bmp != null) activity.runOnUiThread { if (dlg.isShowing) iv.setImageBitmap(bmp) }
            } catch (_: Exception) {}
        }
    }

    private fun openNativeText(pcPath: String, name: String) {
        io.execute {
            val j = httpJson("GET", "$baseUrl/api/files/text?path=${URLEncoder.encode(pcPath, "UTF-8")}&token=${URLEncoder.encode(token, "UTF-8")}")
            val txt = j?.optString("text", "") ?: "Could not load file."
            activity.runOnUiThread {
                val sv = ScrollView(activity)
                val tv = TextView(activity).apply {
                    text = txt
                    setTextColor(Color.parseColor("#E2E8F0"))
                    setBackgroundColor(Color.parseColor("#0B1120"))
                    typeface = Typeface.MONOSPACE
                    textSize = 12f
                    setPadding(12.dp(), 12.dp(), 12.dp(), 12.dp())
                }
                sv.addView(tv)
                AlertDialog.Builder(activity).setTitle(name).setView(sv).setPositiveButton("Close", null).show()
            }
        }
    }

    // ==================== NETWORK & HELPERS ====================
    private fun startConnection() {
        val bm = activity.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val bat = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        wsClient = SyncoraWsClient(
            baseUrl = baseUrl,
            token = token,
            onStatusChanged = { ok, pcName ->
                activity.runOnUiThread {
                    statusBadge?.text = if (ok) (if (pcName.isNotBlank()) pcName else "Connected") else "Reconnecting..."
                    statusBadge?.setTextColor(Color.parseColor(if (ok) "#10B981" else "#F59E0B"))
                }
            },
            onClipboardFromPc = { txt ->
                activity.runOnUiThread {
                    try {
                        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Syncora", txt))
                    } catch (_: Exception) {}
                }
            },
            onFileSettingsChanged = { if (activeTab == 1) activity.runOnUiThread { loadFiles(currentPath) } },
            onScreenFrame = { jpeg ->
                val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                if (bmp != null) activity.runOnUiThread { screenView?.updateFrame(bmp) }
            }
        )
        wsClient?.connectControl(bat, false)
    }

    private fun loadFiles(path: String) {
        io.execute {
            val u = "$baseUrl/api/files/list?path=${URLEncoder.encode(path, "UTF-8")}&show_hidden=${if (showHidden) 1 else 0}&token=${URLEncoder.encode(token, "UTF-8")}"
            val j = httpJson("GET", u)
            activity.runOnUiThread {
                fileItems.clear()
                if (j == null) {
                    filesStatusTv?.text = "Cannot reach PC server"
                    filesStatusTv?.visibility = View.VISIBLE
                } else if (!j.optBoolean("enabled", true)) {
                    filesStatusTv?.text = j.optString("error", "PC File Access is OFF on Dashboard")
                    filesStatusTv?.visibility = View.VISIBLE
                } else {
                    filesStatusTv?.visibility = View.GONE
                    currentPath = j.optString("path", "")
                    parentPath = if (j.isNull("parent")) null else j.optString("parent", "")
                    pathTv?.text = currentPath.ifBlank { "PC Drives" }
                    val arr = j.optJSONArray("items") ?: JSONArray()
                    for (i in 0 until arr.length()) fileItems.add(arr.getJSONObject(i))
                }
                fileAdapter?.notifyDataSetChanged()
            }
        }
    }

    private fun fetchMonitors() {
        io.execute {
            val j = httpJson("GET", "$baseUrl/api/screen/monitors")
            val cnt = j?.optJSONArray("monitors")?.length() ?: 1
            monitorCount = cnt.coerceAtLeast(1)
            activity.runOnUiThread {
                monBtn?.text = "Display $currentMonitor/$monitorCount"
            }
        }
    }

    private fun toggleFullscreen(on: Boolean) {
        isFullscreen = on
        topBar?.visibility = if (on) View.GONE else View.VISIBLE
        bottomNav?.visibility = if (on) View.GONE else View.VISIBLE
        activity.requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    private fun promptQuickType() {
        val et = EditText(activity).apply { hint = "Type text to send to PC..." }
        AlertDialog.Builder(activity)
            .setTitle("Send Text to PC")
            .setView(et)
            .setPositiveButton("Send") { _, _ ->
                val t = et.text.toString()
                if (t.isNotEmpty()) wsClient?.sendTypeText(t)
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun promptNewFolder() {
        val et = EditText(activity).apply { hint = "Folder name" }
        AlertDialog.Builder(activity)
            .setTitle("Create Folder on PC")
            .setView(et)
            .setPositiveButton("Create") { _, _ ->
                val nm = et.text.toString().trim()
                if (nm.isNotEmpty()) {
                    io.execute {
                        httpJson("POST", "$baseUrl/api/files/mkdir?token=${URLEncoder.encode(token, "UTF-8")}",
                            JSONObject().put("path", currentPath).put("name", nm))
                        activity.runOnUiThread { loadFiles(currentPath) }
                    }
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun showItemMenu(it: JSONObject) {
        val name = it.optString("name")
        val path = it.optString("path")
        val isDir = it.optBoolean("is_dir")
        val opts = arrayOf("Download to Phone", "Rename", "Delete")
        AlertDialog.Builder(activity).setTitle(name).setItems(opts) { _, which ->
            when (which) {
                0 -> onDownload(path, name, isDir)
                1 -> {
                    val et = EditText(activity).apply { setText(name) }
                    AlertDialog.Builder(activity).setTitle("Rename").setView(et)
                        .setPositiveButton("Save") { _, _ ->
                            val nn = et.text.toString().trim()
                            if (nn.isNotEmpty()) io.execute {
                                httpJson("POST", "$baseUrl/api/files/rename?token=${URLEncoder.encode(token, "UTF-8")}",
                                    JSONObject().put("path", path).put("new_name", nn))
                                activity.runOnUiThread { loadFiles(currentPath) }
                            }
                        }.setNegativeButton("Cancel", null).show()
                }
                2 -> AlertDialog.Builder(activity).setTitle("Delete $name?")
                    .setPositiveButton("Delete") { _, _ ->
                        io.execute {
                            httpJson("POST", "$baseUrl/api/files/delete?token=${URLEncoder.encode(token, "UTF-8")}",
                                JSONObject().put("path", path))
                            activity.runOnUiThread { loadFiles(currentPath) }
                        }
                    }.setNegativeButton("Cancel", null).show()
            }
        }.show()
    }

    private fun sendPhoneClipboard() {
        try {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val txt = cm.primaryClip?.getItemAt(0)?.coerceToText(activity)?.toString() ?: ""
            if (txt.isNotEmpty()) {
                wsClient?.sendClipboard(txt)
                Toast.makeText(activity, "Clipboard sent to PC", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {}
    }

    private fun httpJson(method: String, urlStr: String, body: JSONObject? = null): JSONObject? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 5000
                readTimeout = 8000
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                }
            }
            val st = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            val txt = st?.bufferedReader()?.readText() ?: ""
            conn.disconnect()
            if (txt.isBlank()) null else JSONObject(txt)
        } catch (_: Exception) { null }
    }

    private fun formatBytes(b: Long): String = when {
        b >= 1_073_741_824 -> String.format("%.2f GB", b / 1_073_741_824.0)
        b >= 1_048_576 -> String.format("%.1f MB", b / 1_048_576.0)
        b >= 1024 -> String.format("%.0f KB", b / 1024.0)
        else -> "$b B"
    }

    fun destroy() {
        stopMusic()
        wsClient?.disconnectControl()
        wsClient = null
        if (isFullscreen) toggleFullscreen(false)
    }
}
