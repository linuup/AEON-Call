package com.aeon.call

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * 自适应全屏与小窗的工业风格扫描框遮罩：
 * 根据顶栏与底栏的实际边界，将扫描框精准居中在相机可视区域正中。
 */
class ScanOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class ScanState {
        SCANNING,
        LOCKED,
        DUPLICATE_WARNING
    }

    private val maskPaint = Paint().apply {
        color = Color.parseColor("#7A000000")
        style = Paint.Style.FILL
    }

    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }

    private val thinBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22C55E")
        style = Paint.Style.STROKE
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
    }

    private val hintBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EBFFFFFF")
        style = Paint.Style.FILL
    }

    private val hintTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F172A")
        textSize = 30f
        textAlign = Paint.Align.CENTER
    }

    private val boxRect = RectF()
    private val pillRect = RectF()
    private var currentState = ScanState.SCANNING

    private var visibleTopPx = 0f
    private var visibleBottomPx = 0f

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun setState(state: ScanState) {
        if (currentState != state) {
            currentState = state
            cornerPaint.color = when (state) {
                ScanState.SCANNING -> Color.parseColor("#22C55E")
                ScanState.LOCKED -> Color.parseColor("#E11D9E")
                ScanState.DUPLICATE_WARNING -> Color.parseColor("#F59E0B")
            }
            invalidate()
        }
    }

    /**
     * 传入顶栏下沿与底栏上沿坐标，确保扫描框在全屏与小窗下都精准居中。
     */
    fun updateVisibleRegion(topPx: Int, bottomPx: Int) {
        val newTop = topPx.toFloat()
        val newBottom = bottomPx.toFloat()
        if (visibleTopPx != newTop || visibleBottomPx != newBottom) {
            visibleTopPx = newTop
            visibleBottomPx = newBottom
            invalidate()
        }
    }

    /** 返回扫描框中心点在 View 高度中的归一化比例（0f..1f），供相机中心对焦与 OCR 中心优先使用 */
    fun getScanCenterYRatio(): Float {
        if (height <= 0) return 0.38f
        val topBound = if (visibleTopPx > 0f) visibleTopPx else height * 0.10f
        val bottomBound = if (visibleBottomPx > topBound) visibleBottomPx else height * 0.72f
        val centerY = (topBound + bottomBound) / 2f
        return (centerY / height.toFloat()).coerceIn(0.20f, 0.75f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val topBound = if (visibleTopPx > 0f) visibleTopPx else h * 0.10f
        val bottomBound = if (visibleBottomPx > topBound + 80f) visibleBottomPx else h * 0.72f
        val availH = (bottomBound - topBound).coerceAtLeast(100f)

        val isCompactWindow = availH < h * 0.48f || availH < 460f
        val boxWidth = w * 0.88f
        val boxHeight = (availH * (if (isCompactWindow) 0.44f else 0.30f))
            .coerceIn(110f, 320f)
            .coerceAtMost(availH * 0.62f)

        val left = (w - boxWidth) / 2f
        val centerY = topBound + availH * 0.50f
        val top = (centerY - boxHeight / 2f).coerceAtLeast(topBound + 12f)
        val right = left + boxWidth
        val bottom = (top + boxHeight).coerceAtMost(bottomBound - 12f)
        boxRect.set(left, top, right, bottom)

        // 绘制暗色遮罩与圆角挖空扫描区
        canvas.drawRect(0f, 0f, w, h, maskPaint)
        canvas.drawRoundRect(boxRect, 20f, 20f, clearPaint)
        canvas.drawRoundRect(boxRect, 20f, 20f, thinBorderPaint)

        // 绘制四角加粗 L 型瞄准角标
        val cornerLen = (boxHeight * 0.24f).coerceIn(24f, 44f)
        canvas.drawLine(left, top + cornerLen, left, top, cornerPaint)
        canvas.drawLine(left, top, left + cornerLen, top, cornerPaint)

        canvas.drawLine(right - cornerLen, top, right, top, cornerPaint)
        canvas.drawLine(right, top, right, top + cornerLen, cornerPaint)

        canvas.drawLine(left, bottom - cornerLen, left, bottom, cornerPaint)
        canvas.drawLine(left, bottom, left + cornerLen, bottom, cornerPaint)

        canvas.drawLine(right - cornerLen, bottom, right, bottom, cornerPaint)
        canvas.drawLine(right, bottom - cornerLen, right, bottom, cornerPaint)

        // 只有在框上方留有足够空间时才画提示胶囊，避免在小窗里挡住相机
        val spaceAbove = top - topBound
        if (spaceAbove >= 62f) {
            hintTextPaint.textSize = if (isCompactWindow) 24f else 30f
            val hintText = context.getString(R.string.hint_align_number)
            val textWidth = hintTextPaint.measureText(hintText)
            val padH = if (isCompactWindow) 20f else 28f
            val pillH = if (isCompactWindow) 44f else 54f
            val pillBottom = top - 14f
            val pillTop = (pillBottom - pillH).coerceAtLeast(topBound + 6f)
            pillRect.set(
                (w / 2f - textWidth / 2f - padH).coerceAtLeast(12f),
                pillTop,
                (w / 2f + textWidth / 2f + padH).coerceAtMost(w - 12f),
                pillBottom
            )
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, hintBgPaint)

            val fm = hintTextPaint.fontMetrics
            val textY = pillRect.centerY() - (fm.ascent + fm.descent) / 2f
            canvas.drawText(hintText, w / 2f, textY, hintTextPaint)
        }
    }
}
