package com.extdial.scanner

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
 * 相机取景框遮罩：在屏幕中上方挖出一条横向扫描框，引导用户对准“手机号 转 分机#”。
 */
class ScanOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val maskPaint = Paint().apply {
        color = Color.parseColor("#88000000")
        style = Paint.Style.FILL
    }

    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22C55E")
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 38f
        textAlign = Paint.Align.CENTER
    }

    private val boxRect = RectF()
    private var isLocked = false

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun setLocked(locked: Boolean) {
        if (isLocked != locked) {
            isLocked = locked
            borderPaint.color = if (locked) {
                Color.parseColor("#38BDF8")
            } else {
                Color.parseColor("#22C55E")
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
        val top = h * 0.34f
        boxRect.set(left, top, left + boxWidth, top + boxHeight)

        // 绘制暗色遮罩
        canvas.drawRect(0f, 0f, w, h, maskPaint)
        // 挖空扫描区域
        canvas.drawRoundRect(boxRect, 24f, 24f, clearPaint)
        // 绘制扫描框边框
        canvas.drawRoundRect(boxRect, 24f, 24f, borderPaint)
        // 框上方绘制提示文字
        val hintText = context.getString(R.string.hint_align_number)
        canvas.drawText(hintText, w / 2f, top - 32f, hintPaint)
    }
}
