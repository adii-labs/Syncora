package com.syncora.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Native Live PC Screen Touch Viewer.
 * Computes exact letterboxed image bounds so every touch maps 1-to-1 to the PC monitor!
 */
class NativeScreenTouchView(
    context: Context,
    private val ws: () -> SyncoraWsClient?
) : AppCompatImageView(context) {

    var touchEnabled: Boolean = true
    var activeMonitor: Int = 1

    private val handler = Handler(Looper.getMainLooper())
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false
    private var longFired = false
    private var twoFingerDrag = false
    private var positioned = false
    private var bmpW = 0
    private var bmpH = 0

    private val longPressRunnable = Runnable {
        longFired = true
        val norm = toNorm(downX, downY)
        if (norm != null && touchEnabled) {
            ws()?.sendTouchAbs(norm.first, norm.second, "click", "right", activeMonitor)
        }
    }

    init {
        setBackgroundColor(Color.parseColor("#020617"))
        scaleType = ScaleType.FIT_CENTER
    }

    fun updateFrame(bmp: Bitmap) {
        bmpW = bmp.width
        bmpH = bmp.height
        setImageBitmap(bmp)
    }

    private fun imageBounds(): RectF? {
        if (bmpW <= 0 || bmpH <= 0 || width <= 0 || height <= 0) return null
        val scale = minOf(width.toFloat() / bmpW, height.toFloat() / bmpH)
        val rw = bmpW * scale
        val rh = bmpH * scale
        val left = (width - rw) / 2f
        val top = (height - rh) / 2f
        return RectF(left, top, left + rw, top + rh)
    }

    private fun toNorm(x: Float, y: Float): Pair<Float, Float>? {
        val r = imageBounds() ?: return null
        if (!r.contains(x, y)) return null
        val nx = ((x - r.left) / r.width()).coerceIn(0f, 1f)
        val ny = ((y - r.top) / r.height()).coerceIn(0f, 1f)
        return nx to ny
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        if (!touchEnabled) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y
                moved = false; longFired = false; twoFingerDrag = false; positioned = false
                if (toNorm(e.x, e.y) != null) {
                    handler.postDelayed(longPressRunnable, 450L)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                handler.removeCallbacks(longPressRunnable)
                if (e.pointerCount == 2) {
                    val norm = toNorm(e.x, e.y)
                    if (norm != null) {
                        twoFingerDrag = true
                        ws()?.sendTouchAbs(norm.first, norm.second, "down", "left", activeMonitor)
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (twoFingerDrag) {
                    val norm = toNorm(e.x, e.y)
                    if (norm != null) ws()?.sendTouchAbs(norm.first, norm.second, "move", "left", activeMonitor)
                    return true
                }
                if (hypot((e.x - downX).toDouble(), (e.y - downY).toDouble()) > 12.0) {
                    handler.removeCallbacks(longPressRunnable)
                    moved = true
                    if (!positioned) {
                        val norm = toNorm(e.x, e.y)
                        if (norm != null) ws()?.sendTouchAbs(norm.first, norm.second, "move", "left", activeMonitor)
                        positioned = true
                    }
                    val dy = ((e.y - lastY) * 4.0f).roundToInt()
                    val dx = (-(e.x - lastX) * 3.0f).roundToInt()
                    if (dy != 0 || dx != 0) ws()?.sendScroll(dx, dy)
                    lastX = e.x; lastY = e.y
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                if (twoFingerDrag) {
                    ws()?.sendMouseBtn("left", "up")
                    twoFingerDrag = false
                } else if (!moved && !longFired) {
                    val norm = toNorm(e.x, e.y)
                    if (norm != null) {
                        ws()?.sendTouchAbs(norm.first, norm.second, "click", "left", activeMonitor)
                    }
                }
            }
        }
        return true
    }
}
