package com.syncora.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 60fps Native Android Laptop-style Trackpad View.
 * - 1-finger drag: smooth cursor movement
 * - 1-finger tap: Left Click
 * - Double-tap & hold: Click & Drag
 * - 2-finger tap: Right Click
 * - 2-finger drag: Smooth Vertical/Horizontal Scroll
 */
class NativeTrackpadView(
    context: Context,
    private val ws: () -> SyncoraWsClient?
) : View(context) {

    var sensitivity: Float = 1.7f
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var lastTapTime = 0L
    private var moved = false
    private var maxPointers = 0
    private var draggingHold = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#111827") }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#243247")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#475569")
        textSize = 34f
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        rect.set(2f, 2f, width - 2f, height - 2f)
        canvas.drawRoundRect(rect, 36f, 36f, bgPaint)
        canvas.drawRoundRect(rect, 36f, 36f, borderPaint)
        canvas.drawText("1-finger move • Tap click • 2-finger scroll", width / 2f, height / 2f, hintPaint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y
                lastX = e.x; lastY = e.y
                downTime = System.currentTimeMillis()
                moved = false
                maxPointers = 1
                if (downTime - lastTapTime < 260L) {
                    draggingHold = true
                    ws()?.sendMouseBtn("left", "down")
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointers = maxOf(maxPointers, e.pointerCount)
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - lastX
                val dy = e.y - lastY
                if (hypot((e.x - downX).toDouble(), (e.y - downY).toDouble()) > 10.0) moved = true
                if (e.pointerCount >= 2) {
                    val sdy = (dy * 4.5f).roundToInt()
                    val sdx = (-dx * 3.5f).roundToInt()
                    if (sdy != 0 || sdx != 0) ws()?.sendScroll(sdx, sdy)
                } else {
                    val mdx = (dx * sensitivity).roundToInt()
                    val mdy = (dy * sensitivity).roundToInt()
                    if (mdx != 0 || mdy != 0) ws()?.sendMouseMove(mdx, mdy)
                }
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (draggingHold) {
                    ws()?.sendMouseBtn("left", "up")
                    draggingHold = false
                } else if (!moved && System.currentTimeMillis() - downTime < 280L) {
                    if (maxPointers >= 2) {
                        ws()?.sendMouseBtn("right", "click")
                    } else {
                        ws()?.sendMouseBtn("left", "click")
                        lastTapTime = System.currentTimeMillis()
                    }
                }
            }
        }
        return true
    }
}
