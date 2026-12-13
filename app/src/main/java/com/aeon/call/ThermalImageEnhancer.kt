package com.aeon.call

import android.graphics.Bitmap
import androidx.camera.core.ImageProxy

/**
 * 轻量级热敏小票图像预处理引擎（纯原生 Kotlin，直接读取 YUV 亮度平面，零 OpenCV 体积开销）：
 * 1. 只裁剪扫描框所在的 ROI 区域并同步按 rotationDegrees 摆正方向；
 * 2. 分位数对比度拉伸（把灰淡热敏字拉黑、暖黄纸底拉白）；
 * 3. 1px 垂直方向轻度暗部补连（专治热敏打印头缺针导致的横向细白缝，如 30727 断层）。
 */
object ThermalImageEnhancer {

    /**
     * 从 CameraX 的 YUV_420_888 ImageProxy 中提取已摆正方向的增强灰度 Bitmap。
     * @param centerYRatio 扫描框中心在竖屏画面中的归一化 Y 位置（0f..1f）
     * @param halfHeightRatio 裁剪区域半高比例（默认上下各取 22%，覆盖跨行分机号）
     */
    fun extractEnhancedRoiBitmap(
        imageProxy: ImageProxy,
        centerYRatio: Float,
        halfHeightRatio: Float = 0.22f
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

        // 计算竖屏坐标系下要裁剪的 ROI 矩形（留出左右 4% 边距，上下围绕扫描框中心）
        val roiLeft = (uprightW * 0.04f).toInt().coerceIn(0, uprightW - 1)
        val roiRight = (uprightW * 0.96f).toInt().coerceIn(roiLeft + 1, uprightW)
        val roiTop = (uprightH * (centerYRatio - halfHeightRatio)).toInt().coerceIn(0, uprightH - 1)
        val roiBottom = (uprightH * (centerYRatio + halfHeightRatio)).toInt().coerceIn(roiTop + 1, uprightH)

        val rawW = roiRight - roiLeft
        val rawH = roiBottom - roiTop
        if (rawW < 32 || rawH < 32) return null

        // 若 ROI 宽度超过 960px，按 2 倍下采样，保证处理耗时稳定在 15~25ms 以内
        val step = if (rawW > 960) 2 else 1
        val outW = (rawW + step - 1) / step
        val outH = (rawH + step - 1) / step
        val total = outW * outH

        // 1. 直接从 Y 平面按旋转映射提取灰度并统计亮度直方图
        val gray = IntArray(total)
        val hist = IntArray(256)
        val bufferLimit = yBuffer.limit()

        var dstIdx = 0
        for (oy in 0 until outH) {
            val uy = roiTop + oy * step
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
                hist[lum]++
            }
        }

        // 2. 分位数自适应对比度拉伸（10% 黑点 ~ 78% 白点）
        val loTarget = (total * 0.10f).toInt()
        val hiTarget = (total * 0.78f).toInt()
        var acc = 0
        var lo = 0
        var hi = 255
        for (i in 0..255) {
            acc += hist[i]
            if (acc >= loTarget) {
                lo = i
                break
            }
        }
        acc = 0
        for (i in 0..255) {
            acc += hist[i]
            if (acc >= hiTarget) {
                hi = i
                break
            }
        }
        val range = (hi - lo).coerceAtLeast(24)

        val stretched = IntArray(total)
        for (i in 0 until total) {
            val v = ((gray[i] - lo) * 255) / range
            stretched[i] = v.coerceIn(0, 255)
        }

        // 3. 1px 垂直方向轻度暗部补连（专治热敏纸横向白线断针，同时避免左右数字粘连）
        val pixels = IntArray(total)
        for (y in 0 until outH) {
            val rowOffset = y * outW
            val upOffset = (y - 1).coerceAtLeast(0) * outW
            val downOffset = (y + 1).coerceAtMost(outH - 1) * outW
            for (x in 0 until outW) {
                val c = stretched[rowOffset + x]
                val u = stretched[upOffset + x]
                val d = stretched[downOffset + x]
                val minVertical = minOf(c, u, d)
                // 仅在浅色断缝夹在上下暗笔画之间时强力补连，普通背景不受影响
                val enhanced = if (c > 120 && u < 110 && d < 110) {
                    minVertical
                } else {
                    (c * 7 + minVertical * 3) / 10
                }
                pixels[rowOffset + x] = (0xFF shl 24) or (enhanced shl 16) or (enhanced shl 8) or enhanced
            }
        }

        val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, outW, 0, 0, outW, outH)
        return bitmap
    }
}
