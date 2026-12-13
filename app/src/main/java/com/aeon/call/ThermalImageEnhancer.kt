package com.aeon.call

import android.graphics.Bitmap
import androidx.camera.core.ImageProxy

/**
 * 轻量级热敏小票图像预处理引擎（纯原生 Kotlin，直接读取 YUV 亮度平面，零 OpenCV 体积开销）：
 * 1. 只裁剪扫描框所在的 ROI 区域并同步按 rotationDegrees 摆正方向；
 * 2. 2D 积分图局部自适应对比度增强（专治纸张褶皱、一半阴影一半反光）；
 * 3. 1px 垂直方向条件式暗部补连（专治热敏打印头缺针导致的横向细白缝，如 30727 断层）。
 */
object ThermalImageEnhancer {

    fun extractEnhancedRoiBitmap(
        imageProxy: ImageProxy,
        centerYRatio: Float,
        halfHeightRatio: Float = 0.28f
    ): Bitmap? = try {
        extractInternal(imageProxy, centerYRatio, halfHeightRatio)
    } catch (_: Exception) {
        null
    }

    private fun extractInternal(
        imageProxy: ImageProxy,
        centerYRatio: Float,
        halfHeightRatio: Float
    ): Bitmap? {
        val planes = imageProxy.planes
        if (planes.isEmpty()) return null

        val yPlane = planes[0]
        val yBuffer = yPlane.buffer
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        val srcW = imageProxy.width
        val srcH = imageProxy.height
        val rotation = imageProxy.imageInfo.rotationDegrees

        val uprightW = if (rotation == 90 || rotation == 270) srcH else srcW
        val uprightH = if (rotation == 90 || rotation == 270) srcW else srcH
        if (uprightW <= 0 || uprightH <= 0) return null

        val roiLeft = (uprightW * 0.04f).toInt().coerceIn(0, uprightW - 1)
        val roiRight = (uprightW * 0.96f).toInt().coerceIn(roiLeft + 1, uprightW)
        val roiTop = (uprightH * (centerYRatio - halfHeightRatio)).toInt().coerceIn(0, uprightH - 1)
        val roiBottom = (uprightH * (centerYRatio + halfHeightRatio)).toInt().coerceIn(roiTop + 1, uprightH)

        val rawW = roiRight - roiLeft
        val rawH = roiBottom - roiTop
        if (rawW < 32 || rawH < 32) return null

        val step = if (rawW > 960) 2 else 1
        val outW = (rawW + step - 1) / step
        val outH = (rawH + step - 1) / step
        val total = outW * outH

        // 1. 直接从 Y 平面按旋转映射提取灰度并同步构建 2D 积分图
        val gray = IntArray(total)
        val integral = LongArray((outW + 1) * (outH + 1))
        val bufferLimit = yBuffer.limit()
        val intStride = outW + 1

        var dstIdx = 0
        for (oy in 0 until outH) {
            val uy = roiTop + oy * step
            var rowSum = 0L
            val intRow = (oy + 1) * intStride
            val intPrevRow = oy * intStride
            for (ox in 0 until outW) {
                val ux = roiLeft + ox * step
                val sx: Int
                val sy: Int
                when (rotation) {
                    90 -> {
                        sx = uy
                        sy = srcH - 1 - ux
                    }
                    180 -> {
                        sx = srcW - 1 - ux
                        sy = srcH - 1 - uy
                    }
                    270 -> {
                        sx = srcW - 1 - uy
                        sy = ux
                    }
                    else -> {
                        sx = ux
                        sy = uy
                    }
                }
                val clampedX = sx.coerceIn(0, srcW - 1)
                val clampedY = sy.coerceIn(0, srcH - 1)
                val pos = clampedY * rowStride + clampedX * pixelStride
                val lum = if (pos in 0 until bufferLimit) {
                    yBuffer.get(pos).toInt() and 0xFF
                } else {
                    255
                }
                gray[dstIdx++] = lum
                rowSum += lum
                integral[intRow + ox + 1] = integral[intPrevRow + ox + 1] + rowSum
            }
        }

        // 2. 积分图局部自适应软对比度增强（半径 12px，25×25 窗口）：
        // 即使小票一半在阴影一半在强反光下，也能把每个局部区域都抠成均匀白底黑字，同时保留灰度抗锯齿细节
        val radius = 12
        val normalized = IntArray(total)
        for (y in 0 until outH) {
            val y1 = (y - radius).coerceAtLeast(0)
            val y2 = (y + radius).coerceAtMost(outH - 1)
            val r1 = y1 * intStride
            val r2 = (y2 + 1) * intStride
            val rowOffset = y * outW
            for (x in 0 until outW) {
                val x1 = (x - radius).coerceAtLeast(0)
                val x2 = (x + radius).coerceAtMost(outW - 1)
                val area = (x2 - x1 + 1) * (y2 - y1 + 1)
                val sum = integral[r2 + x2 + 1] -
                    integral[r1 + x2 + 1] -
                    integral[r2 + x1] +
                    integral[r1 + x1]
                val localMean = (sum / area).toInt()
                val diff = localMean - gray[rowOffset + x]
                // diff > 8 代表比周围纸底暗（文字笔画），按斜率平滑压黑；纸底拉到纯白 255
                val enhanced = if (diff <= 6) {
                    255
                } else {
                    (255 - (diff - 6) * 5).coerceIn(0, 255)
                }
                normalized[rowOffset + x] = enhanced
            }
        }

        // 3. 1px 垂直方向条件式暗部补连（专治热敏纸横向白线断针，同时避免左右数字粘连）
        val pixels = IntArray(total)
        for (y in 0 until outH) {
            val rowOffset = y * outW
            val upOffset = (y - 1).coerceAtLeast(0) * outW
            val downOffset = (y + 1).coerceAtMost(outH - 1) * outW
            for (x in 0 until outW) {
                val c = normalized[rowOffset + x]
                val u = normalized[upOffset + x]
                val d = normalized[downOffset + x]
                val minVertical = minOf(c, u, d)
                val finalLum = if (c > 120 && u < 110 && d < 110) {
                    minVertical
                } else {
                    (c * 7 + minVertical * 3) / 10
                }
                pixels[rowOffset + x] =
                    (0xFF shl 24) or (finalLum shl 16) or (finalLum shl 8) or finalLum
            }
        }

        val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, outW, 0, 0, outW, outH)
        return bitmap
    }
}
