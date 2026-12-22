package com.example.truckqueuealarm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.max

class OverlayView(context: Context) : View(context) {
    var gridMode = false
    var gridRows = 6
        private set
    var gridCols = 4
        private set
    var selectedCells = BooleanArray(gridRows * gridCols)
        private set
    var cellScores = FloatArray(gridRows * gridCols)
    var activeMotionThreshold = 20f
    var detections: List<Detection> = emptyList()
    var onGridChanged: (() -> Unit)? = null

    var roiLeft = 0.25f
    var roiTop = 0.30f
    var roiRight = 0.75f
    var roiBottom = 0.65f

    var armed = false
    var alarmTriggered = false
    var locked = false

    private val density = resources.displayMetrics.density

    private val dimPaint = Paint().apply {
        color = Color.argb(115, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val cellFillPaint = Paint().apply {
        style = Paint.Style.FILL
    }
    private val gridLinePaint = Paint().apply {
        color = Color.argb(110, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val cellBorderPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        isAntiAlias = true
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
    private val detBoxPaint = Paint().apply {
        style = Paint.Style.STROKE
        isAntiAlias = true
    }
    private val detLabelBgPaint = Paint().apply {
        style = Paint.Style.FILL
    }
    private val detTextPaint = Paint().apply {
        color = Color.WHITE
        textSize = 11f * density
        isAntiAlias = true
    }

    // ROI drag state
    private var dragMode = 0 // 0=none, 1=move, 2=resize
    private var lastX = 0f
    private var lastY = 0f
    private val handleRadiusPx = 30f * density

    // Grid paint-drag state
    private var paintTargetValue = true
    private var lastPaintedIdx = -1
    private var gridModifiedInGesture = false

    fun setGridSize(
        rows: Int,
        cols: Int,
        presetMask: BooleanArray? = null,
        remapExisting: Boolean = true
    ) {
        val safeRows = rows.coerceIn(2, 16)
        val safeCols = cols.coerceIn(2, 12)
        val newSize = safeRows * safeCols
        val newSel = when {
            presetMask != null && presetMask.size == newSize -> presetMask.copyOf()
            remapExisting && selectedCells.size == gridRows * gridCols && selectedCells.any { it } -> {
                BooleanArray(newSize) { idx ->
                    val nr = idx / safeCols
                    val nc = idx % safeCols
                    val oldR = (((nr + 0.5f) / safeRows) * gridRows).toInt().coerceIn(0, gridRows - 1)
                    val oldC = (((nc + 0.5f) / safeCols) * gridCols).toInt().coerceIn(0, gridCols - 1)
                    selectedCells[oldR * gridCols + oldC]
                }
            }
            else -> BooleanArray(newSize)
        }
        gridRows = safeRows
        gridCols = safeCols
        selectedCells = newSel
        cellScores = FloatArray(newSize)
        invalidate()
    }

    fun selectAllCells(selected: Boolean) {
        selectedCells.fill(selected)
        if (!selected) cellScores.fill(0f)
        onGridChanged?.invoke()
        invalidate()
    }

    fun exportSelectionString(): String =
        buildString(selectedCells.size) {
            for (b in selectedCells) append(if (b) '1' else '0')
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (gridMode) {
            drawGridMode(canvas, w, h)
            drawDetections(canvas, w, h)
        } else {
            drawRoiMode(canvas, w, h)
        }
    }

    private fun drawRoiMode(canvas: Canvas, w: Float, h: Float) {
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
            val hs = 11f * density
            canvas.drawRect(r - hs, b - hs, r + hs / 2f, b + hs / 2f, handlePaint)
        }
    }

    private fun drawGridMode(canvas: Canvas, w: Float, h: Float) {
        val total = gridRows * gridCols
        if (selectedCells.size != total) return
        val hasScores = cellScores.size == total
        val cw = w / gridCols
        val ch = h / gridRows

        for (r in 0 until gridRows) {
            val top = r * ch
            val bottom = top + ch
            for (c in 0 until gridCols) {
                val left = c * cw
                val right = left + cw
                val idx = r * gridCols + c
                val selected = selectedCells[idx]
                val score = if (hasScores) cellScores[idx] else 0f

                if (!selected) {
                    canvas.drawRect(left, top, right, bottom, dimPaint)
                } else {
                    cellFillPaint.color = when {
                        alarmTriggered && score >= activeMotionThreshold -> Color.argb(115, 255, 23, 68)
                        armed && score >= activeMotionThreshold -> Color.argb(95, 255, 109, 0)
                        armed -> Color.argb(42, 0, 230, 118)
                        else -> Color.argb(58, 255, 214, 0)
                    }
                    canvas.drawRect(left, top, right, bottom, cellFillPaint)
                }
            }
        }

        for (c in 1 until gridCols) {
            val x = c * cw
            canvas.drawLine(x, 0f, x, h, gridLinePaint)
        }
        for (r in 1 until gridRows) {
            val y = r * ch
            canvas.drawLine(0f, y, w, y, gridLinePaint)
        }

        val inset = 2f * density
        for (r in 0 until gridRows) {
            val top = r * ch
            val bottom = top + ch
            for (c in 0 until gridCols) {
                val idx = r * gridCols + c
                if (!selectedCells[idx]) continue
                val left = c * cw
                val right = left + cw
                val score = if (hasScores) cellScores[idx] else 0f

                cellBorderPaint.color = when {
                    alarmTriggered && score >= activeMotionThreshold -> Color.parseColor("#FF1744")
                    armed && score >= activeMotionThreshold -> Color.parseColor("#FF6D00")
                    armed -> Color.parseColor("#00E676")
                    else -> Color.parseColor("#FFD600")
                }
                canvas.drawRect(left + inset, top + inset, right - inset, bottom - inset, cellBorderPaint)
            }
        }
    }

    private fun drawDetections(canvas: Canvas, w: Float, h: Float) {
        if (detections.isEmpty()) return
        val pad = 4f * density
        val textH = detTextPaint.textSize + 4f * density

        for (det in detections) {
            val l = det.left * w
            val t = det.top * h
            val r = det.right * w
            val b = det.bottom * h

            val baseColor = when (det.category) {
                TargetCategory.PERSON -> Color.parseColor("#00E5FF")
                TargetCategory.VEHICLE -> Color.parseColor("#FFAB00")
                TargetCategory.ANIMAL -> Color.parseColor("#76FF03")
            }
            val drawColor = if (det.matched && alarmTriggered) Color.parseColor("#FF1744") else baseColor
            detBoxPaint.color = drawColor
            detBoxPaint.strokeWidth = (if (det.matched) 3.5f else 2f) * density
            canvas.drawRect(l, t, r, b, detBoxPaint)

            val label = "${det.category.displayRo} ${(det.confidence * 100).toInt()}%"
            val tw = detTextPaint.measureText(label)
            val bgTop = if (t - textH >= 0f) t - textH else t
            val bgBottom = bgTop + textH
            val bgLeft = l.coerceIn(0f, max(0f, w - tw - pad * 2f))
            val bgRight = (bgLeft + tw + pad * 2f).coerceAtMost(w)

            detLabelBgPaint.color = Color.argb(if (det.matched) 220 else 155, 0, 0, 0)
            canvas.drawRect(bgLeft, bgTop, bgRight, bgBottom, detLabelBgPaint)
            detTextPaint.color = drawColor
            canvas.drawText(label, bgLeft + pad, bgBottom - 4f * density, detTextPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (locked) return false
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return false

        return if (gridMode) {
            handleGridTouch(event, w, h)
        } else {
            handleRoiTouch(event, w, h)
        }
    }

    private fun handleGridTouch(event: MotionEvent, w: Float, h: Float): Boolean {
        val total = gridRows * gridCols
        if (selectedCells.size != total) return false
        val col = ((event.x / w) * gridCols).toInt().coerceIn(0, gridCols - 1)
        val row = ((event.y / h) * gridRows).toInt().coerceIn(0, gridRows - 1)
        val idx = row * gridCols + col

        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                paintTargetValue = !selectedCells[idx]
                selectedCells[idx] = paintTargetValue
                lastPaintedIdx = idx
                gridModifiedInGesture = true
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (idx != lastPaintedIdx) {
                    selectedCells[idx] = paintTargetValue
                    lastPaintedIdx = idx
                    gridModifiedInGesture = true
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                lastPaintedIdx = -1
                if (gridModifiedInGesture) {
                    gridModifiedInGesture = false
                    onGridChanged?.invoke()
                }
                performClick()
                return true
            }
        }
        return false
    }

    private fun handleRoiTouch(event: MotionEvent, w: Float, h: Float): Boolean {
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
