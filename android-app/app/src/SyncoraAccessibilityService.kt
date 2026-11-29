package com.syncora.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

/**
 * Syncora v1.0.0 (Phase 5) — Remote Phone Control Accessibility Service
 * Receives normalized tap/swipe/navigation commands from the Syncora PC Dashboard
 * and performs real touch gestures on the Android screen.
 */
class SyncoraAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: SyncoraAccessibilityService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    private fun screenSize(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    /** Perform a tap at normalized coordinates (nx, ny in 0.0..1.0). */
    fun performTap(nx: Float, ny: Float) {
        val (w, h) = screenSize()
        val x = (nx.coerceIn(0f, 1f) * w)
        val y = (ny.coerceIn(0f, 1f) * h)
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 45L))
            .build()
        dispatchGesture(gesture, null, null)
    }

    /** Perform a swipe from (x1, y1) to (x2, y2) in normalized coordinates. */
    fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 220L) {
        val (w, h) = screenSize()
        val path = Path().apply {
            moveTo(x1.coerceIn(0f, 1f) * w, y1.coerceIn(0f, 1f) * h)
            lineTo(x2.coerceIn(0f, 1f) * w, y2.coerceIn(0f, 1f) * h)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        dispatchGesture(gesture, null, null)
    }

    /** Trigger Android system buttons: BACK, HOME, RECENTS, NOTIFICATIONS. */
    fun performSystemAction(action: String) {
        val code = when (action.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> return
        }
        performGlobalAction(code)
    }
}
