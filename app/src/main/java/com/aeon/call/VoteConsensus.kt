package com.aeon.call

import com.aeon.call.NumberParser.ParsedNumber

/**
 * 置信度加权 + 逐位多数投票融合引擎：
 * 1. 过滤极低置信度（< 0.45）的模糊帧，防止脏帧污染；
 * 2. 相同分机号累计达到高置信度票数时快速锁定（正常 2 帧秒锁）；
 * 3. 若因多处热敏断针导致每帧各错 1 位，自动触发“逐位加权多数投票”，3 帧融合出 100% 正确的完整号码；
 * 4. 普通手机号依然保持 1.1 秒防抢跑保护，且只要窗口内出现分机号样本就不抢跑。
 */
class VoteConsensus(
    private val windowSize: Int = 6,
    private val minConfidence: Float = 0.45f,
    private val plainConfirmMs: Long = 1100L,
    private val maxSampleAgeMs: Long = 4000L
) {
    private data class Sample(
        val number: ParsedNumber,
        val weight: Float,
        val timestamp: Long
    )

    private val window = ArrayDeque<Sample>()
    private var plainPhoneFirstSeenMs = 0L
    private var lastPlainPhone: String? = null

    fun reset() {
        window.clear()
        plainPhoneFirstSeenMs = 0L
        lastPlainPhone = null
    }

    /**
     * 提交一帧识别结果与置信度，若达到锁定共识则返回最终号码，否则返回 null。
     */
    fun submit(candidate: ParsedNumber, confidence: Float, nowMs: Long): ParsedNumber? {
        val clampedConf = confidence.coerceIn(0f, 1f)
        if (clampedConf < minConfidence) return null

        // 清理超过 4 秒的过期旧帧，防止上一张单据残留帧干扰新单据
        while (window.isNotEmpty() && nowMs - window.first().timestamp > maxSampleAgeMs) {
            window.removeFirst()
        }

        window.addLast(Sample(candidate, clampedConf, nowMs))
        while (window.size > windowSize) {
            window.removeFirst()
        }

        val extSamples = window.filter { it.number.hasExtension }
        if (extSamples.isNotEmpty()) {
            plainPhoneFirstSeenMs = 0L
            lastPlainPhone = null

            // 1. 精准一致快通道：同号码至少 2 帧且累计权重 >= 1.4
            val exactMatches = extSamples.filter { it.number == candidate }
            val exactWeight = exactMatches.sumOf { it.weight.toDouble() }.toFloat()
            if (exactMatches.size >= 2 && exactWeight >= 1.4f) {
                return candidate
            }

            // 2. 逐位多数投票融合通道（专治多处断针：第1帧错第3位、第2帧错第6位…）
            val fused = tryDigitLevelFusion(extSamples)
            if (fused != null) {
                return fused
            }
            return null
        }

        // 3. 纯普通手机号通道（窗口内完全无分机样本时才累计计时）
        if (candidate.phone != lastPlainPhone) {
            lastPlainPhone = candidate.phone
            plainPhoneFirstSeenMs = nowMs
        }
        val plainMatches = window.filter { !it.number.hasExtension && it.number.phone == candidate.phone }
        val plainWeight = plainMatches.sumOf { it.weight.toDouble() }.toFloat()
        if (plainMatches.size >= 4 &&
            plainWeight >= 2.8f &&
            (nowMs - plainPhoneFirstSeenMs) >= plainConfirmMs
        ) {
            return candidate
        }
        return null
    }

    /**
     * 对同分机位数的样本做逐位加权多数投票。
     * 只有当样本数 >= 3 且每一位胜出数字的加权占比都 >= 60% 时才融合锁定，防止误拼两个不同号码。
     */
    private fun tryDigitLevelFusion(extSamples: List<Sample>): ParsedNumber? {
        val groupedByExtLen = extSamples.groupBy { it.number.ext?.length ?: 0 }
        for ((extLen, group) in groupedByExtLen) {
            if (extLen <= 0 || group.size < 3) continue
            val validGroup = group.filter { it.number.phone.length == 11 && it.number.ext?.length == extLen }
            if (validGroup.size < 3) continue

            val fusedPhone = fuseDigits(validGroup.map { it.number.phone to it.weight }, 11) ?: continue
            val fusedExt = fuseDigits(validGroup.map { (it.number.ext ?: "") to it.weight }, extLen) ?: continue

            // 校验融合后的手机号仍满足基本格式
            if (!fusedPhone.startsWith("1") || fusedPhone[1] !in '3'..'9') continue
            val appendHash = validGroup.last().number.appendHash
            return ParsedNumber(phone = fusedPhone, ext = fusedExt, appendHash = appendHash)
        }
        return null
    }

    private fun fuseDigits(samples: List<Pair<String, Float>>, length: Int): String? {
        val totalWeight = samples.sumOf { it.second.toDouble() }.toFloat()
        if (totalWeight <= 0f) return null

        val result = StringBuilder(length)
        for (pos in 0 until length) {
            val votes = FloatArray(10)
            for ((str, weight) in samples) {
                val digit = str[pos] - '0'
                if (digit in 0..9) {
                    votes[digit] += weight
                }
            }
            var bestDigit = -1
            var bestWeight = 0f
            for (d in 0..9) {
                if (votes[d] > bestWeight) {
                    bestWeight = votes[d]
                    bestDigit = d
                }
            }
            if (bestDigit == -1 || bestWeight / totalWeight < 0.60f) {
                return null
            }
            result.append(('0'.code + bestDigit).toChar())
        }
        return result.toString()
    }
}
