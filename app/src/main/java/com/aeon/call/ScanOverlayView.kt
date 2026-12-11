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
 * 现代工业风格扫描取景框遮罩：
 * - 四周半透明暗遮罩 + 中间圆角挖空扫描窗
 * - 四角加粗 L 型瞄准角标（扫描中绿 / 已锁定永旺洋红 / 重复提醒琥珀橙）
 * - 框上方圆角胶囊提示文字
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
        color = Color.parseColor("#88000000")
        style = Paint.Style.FILL
    }

    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }

    private val thinBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22C55E")
        style = Paint.Style.STROKE
        strokeWidth = 9f
        strokeCap = Paint.Cap.ROUND
    }

    private val hintBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EBFFFFFF")
        style = Paint.Style.FILL
    }

    private val hintTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F172A")
        textSize = 33f
        textAlign = Paint.Align.CENTER
    }

    private val boxRect = RectF()
    private val pillRect = RectF()
    private var currentState = ScanState.SCANNING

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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()

        val boxWidth = w * 0.88f
        val boxHeight = h * 0.16f
        val left = (w - boxWidth) / 2f
        val top = h * 0.30f
        val right = left + boxWidth
        val bottom = top + boxHeight
        boxRect.set(left, top, right, bottom)

        // 绘制暗色遮罩与圆角挖空扫描区
        canvas.drawRect(0f, 0f, w, h, maskPaint)
        canvas.drawRoundRect(boxRect, 24f, 24f, clearPaint)
        canvas.drawRoundRect(boxRect, 24f, 24f, thinBorderPaint)

        // 绘制四角加粗 L 型瞄准角标
        val cornerLen = 44f
        // 左上
        canvas.drawLine(left, top + cornerLen, left, top, cornerPaint)
        canvas.drawLine(left, top, left + cornerLen, top, cornerPaint)
        // 右上
        canvas.drawLine(right - cornerLen, top, right, top, cornerPaint)
        canvas.drawLine(right, top, right, top + cornerLen, cornerPaint)
        // 左下
        canvas.drawLine(left, bottom - cornerLen, left, bottom, cornerPaint)
        canvas.drawLine(left, bottom, left + cornerLen, bottom, cornerPaint)
        // 右下
        canvas.drawLine(right - cornerLen, bottom, right, bottom, cornerPaint)
        canvas.drawLine(right, bottom - cornerLen, right, bottom, cornerPaint)

        // 框上方提示胶囊
        val hintText = context.getString(R.string.hint_align_number)
        val textWidth = hintTextPaint.measureText(hintText)
        val padH = 34f
        val pillH = 62f
        val pillBottom = top - 28f
        val pillTop = pillBottom - pillH
        pillRect.set(
            w / 2f - textWidth / 2f - padH,
            pillTop,
            w / 2f + textWidth / 2f + padH,
            pillBottom
        )
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, hintBgPaint)

        val fm = hintTextPaint.fontMetrics
        val textY = pillRect.centerY() - (fm.ascent + fm.descent) / 2f
        canvas.drawText(hintText, w / 2f, textY, hintTextPaint)
    }
}
