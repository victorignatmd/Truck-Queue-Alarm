package com.example.truckqueuealarm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

class OverlayView(context: Context) : View(context) {
    var roiLeft = 0.25f
    var roiTop = 0.30f
    var roiRight = 0.75f
    var roiBottom = 0.65f

    var armed = false
    var alarmTriggered = false
    var locked = false

    private val dimPaint = Paint().apply {
        color = Color.argb(115, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        isAntiAlias = true
    }
    private val handlePaint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private var dragMode = 0 // 0=none, 1=move, 2=resize
    private var lastX = 0f
    private var lastY = 0f
    private val handleRadiusPx = 30f * resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val l = roiLeft * w
        val t = roiTop * h
        val r = roiRight * w
        val b = roiBottom * h

        canvas.drawRect(0f, 0f, w, t, dimPaint)
        canvas.drawRect(0f, b, w, h, dimPaint)
        canvas.drawRect(0f, t, l, b, dimPaint)
        canvas.drawRect(r, t, w, b, dimPaint)

        val activeColor = when {
            alarmTriggered -> Color.parseColor("#FF1744")
            armed -> Color.parseColor("#00E676")
            else -> Color.parseColor("#FFD600")
        }
        borderPaint.color = activeColor
        canvas.drawRect(l, t, r, b, borderPaint)

        if (!locked) {
            handlePaint.color = activeColor
            val hs = 11f * resources.displayMetrics.density
            canvas.drawRect(r - hs, b - hs, r + hs / 2f, b + hs / 2f, handlePaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (locked) return false
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return false

        val x = event.x
        val y = event.y
        val l = roiLeft * w
        val t = roiTop * h
        val r = roiRight * w
        val b = roiBottom * h

        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                dragMode = when {
                    hypot(x - r, y - b) <= handleRadiusPx -> 2
                    x in l..r && y in t..b -> 1
                    else -> 0
                }
                lastX = x
                lastY = y
                if (dragMode != 0) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragMode == 0) return false
                val dx = (x - lastX) / w
                val dy = (y - lastY) / h
                lastX = x
                lastY = y

                if (dragMode == 1) {
                    val rw = roiRight - roiLeft
                    val rh = roiBottom - roiTop
                    val nl = (roiLeft + dx).coerceIn(0f, 1f - rw)
                    val nt = (roiTop + dy).coerceIn(0f, 1f - rh)
                    roiLeft = nl
                    roiTop = nt
                    roiRight = nl + rw
                    roiBottom = nt + rh
                } else if (dragMode == 2) {
                    roiRight = (roiRight + dx).coerceIn(roiLeft + 0.10f, 1f)
                    roiBottom = (roiBottom + dy).coerceIn(roiTop + 0.10f, 1f)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val handled = dragMode != 0
                dragMode = 0
                if (handled) performClick()
                return handled
            }
        }
        return false
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
