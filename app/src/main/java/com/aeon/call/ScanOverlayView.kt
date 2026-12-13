package com.aeon.call

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * 方案 A：全屏 100% 明亮无遮罩纯净取景覆盖层。
 * - 去掉暗色遮罩与死框，小窗和全屏下相机画面完全通透；
 * - 扫描中仅在可视区顶部显示极轻提示胶囊 + 画面中心微弱十字参考点；
 * - 识别锁定后在号码实际位置绘制精致的动态高亮圆角框（所见即所得）。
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

    private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
    }

    private val highlightFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2EE11D9E")
        style = Paint.Style.FILL
    }

    private val highlightStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E11D9E")
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    private val hintBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D9FFFFFF")
        style = Paint.Style.FILL
    }

    private val hintTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F172A")
        textSize = 28f
        textAlign = Paint.Align.CENTER
    }

    private val pillRect = RectF()
    private val drawHighlightRect = RectF()
    private var normalizedHighlightRect: RectF? = null
    private var currentState = ScanState.SCANNING

    private var visibleTopPx = 0f
    private var visibleBottomPx = 0f

    fun setState(state: ScanState) {
        if (currentState != state) {
            currentState = state
            when (state) {
                ScanState.SCANNING -> {
                    normalizedHighlightRect = null
                }
                ScanState.LOCKED -> {
                    highlightFillPaint.color = Color.parseColor("#2EE11D9E")
                    highlightStrokePaint.color = Color.parseColor("#E11D9E")
                }
                ScanState.DUPLICATE_WARNING -> {
                    highlightFillPaint.color = Color.parseColor("#33F59E0B")
                    highlightStrokePaint.color = Color.parseColor("#F59E0B")
                }
            }
            invalidate()
        }
    }

    /**
     * 设置识别到号码的归一化屏幕坐标（0f..1f），在画面上动态高亮圈出。
     */
    fun setHighlightRect(normRect: RectF?) {
        normalizedHighlightRect = normRect?.let { RectF(it) }
        invalidate()
    }

    fun updateVisibleRegion(topPx: Int, bottomPx: Int) {
        val newTop = topPx.toFloat()
        val newBottom = bottomPx.toFloat()
        if (visibleTopPx != newTop || visibleBottomPx != newBottom) {
            visibleTopPx = newTop
            visibleBottomPx = newBottom
            invalidate()
        }
    }

    fun getScanCenterYRatio(): Float {
        if (height <= 0) return 0.42f
        val topBound = if (visibleTopPx > 0f) visibleTopPx else height * 0.08f
        val bottomBound = if (visibleBottomPx > topBound) visibleBottomPx else height * 0.76f
        val centerY = (topBound + bottomBound) / 2f
        return (centerY / height.toFloat()).coerceIn(0.20f, 0.75f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val topBound = if (visibleTopPx > 0f) visibleTopPx else h * 0.08f
        val bottomBound = if (visibleBottomPx > topBound + 60f) visibleBottomPx else h * 0.76f
        val availH = (bottomBound - topBound).coerceAtLeast(80f)

        // 1. 扫描中：在中心画极轻淡十字参考点，完全不挡视线
        if (currentState == ScanState.SCANNING) {
            val cx = w / 2f
            val cy = topBound + availH / 2f
            val arm = 18f
            canvas.drawLine(cx - arm, cy, cx + arm, cy, crosshairPaint)
            canvas.drawLine(cx, cy - arm, cx, cy + arm, crosshairPaint)
        }

        // 2. 识别锁定/重复提醒：在号码实际位置绘制动态圆角高亮框
        normalizedHighlightRect?.let { norm ->
            val pad = 16f
            drawHighlightRect.set(
                (norm.left * w - pad).coerceAtLeast(8f),
                (norm.top * h - pad).coerceAtLeast(topBound + 4f),
                (norm.right * w + pad).coerceAtMost(w - 8f),
                (norm.bottom * h + pad).coerceAtMost(bottomBound - 4f)
            )
            if (drawHighlightRect.width() > 20f && drawHighlightRect.height() > 12f) {
                canvas.drawRoundRect(drawHighlightRect, 14f, 14f, highlightFillPaint)
                canvas.drawRoundRect(drawHighlightRect, 14f, 14f, highlightStrokePaint)
            }
        }

        // 3. 顶栏下方极轻小提示胶囊（仅空间足够时绘制）
        if (currentState == ScanState.SCANNING && availH >= 180f) {
            val isCompact = availH < 420f
            hintTextPaint.textSize = if (isCompact) 22f else 26f
            val hintText = context.getString(R.string.hint_align_number)
            val textWidth = hintTextPaint.measureText(hintText)
            val padH = if (isCompact) 18f else 24f
            val pillH = if (isCompact) 38f else 46f
            val pillTop = topBound + 10f
            val pillBottom = pillTop + pillH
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
