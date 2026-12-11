package com.aeon.call

/**
 * 解析“11位手机号 + 分机号”以及普通 11 位手机号的工具类。
 * 支持自定义分机位数与末尾是否附加 #，并对未识别成功的情况输出可读的异常分析。
 */
object NumberParser {

    /**
     * 分机号持久化配置。
     * @param digits 期望分机位数；0 表示不限（2~6位），默认 3 位。
     * @param appendHash 拨号时分机末尾是否自动加 #，默认 true。
     */
    data class ExtConfig(
        val digits: Int = 3,
        val appendHash: Boolean = true
    ) {
        fun digitsLabel(): String = if (digits == 0) "2~6位" else "${digits}位"

        fun summaryLabel(): String =
            if (appendHash) "${digitsLabel()}+#" else digitsLabel()
    }

    enum class DialMode(val separator: String, val label: String) {
        AUTO_2S(",", "2秒 (,)"),
        AUTO_4S(",,", "4秒 (,,)"),
        AUTO_6S(",,,", "6秒 (,,,)"),
        WAIT_CONFIRM(";", "手动 (;)")
    }

    data class ParsedNumber(
        val phone: String,
        val ext: String? = null,
        val appendHash: Boolean = true
    ) {
        val hasExtension: Boolean get() = !ext.isNullOrBlank()

        private fun hashSuffix(): String = if (appendHash) "#" else ""
        private fun encodedHashSuffix(): String = if (appendHash) "%23" else ""

        /** 用于弹窗/文本展示的清晰格式 */
        fun displayText(): String =
            if (hasExtension) "$phone 转 $ext${hashSuffix()}" else phone

        /** 徽章短文本 */
        fun badgeText(): String =
            if (hasExtension) "转 $ext${hashSuffix()}" else "直拨"

        /** 实际传入拨号盘的格式（可读形式） */
        fun dialReadable(mode: DialMode): String =
            if (hasExtension) "$phone${mode.separator}$ext${hashSuffix()}" else phone

        /** 传入 tel: URI 的编码格式（# 必须编码为 %23，否则安卓会截断） */
        fun toTelUriString(mode: DialMode): String =
            if (hasExtension) "tel:$phone${mode.separator}$ext${encodedHashSuffix()}" else "tel:$phone"
    }

    sealed class ParseOutcome {
        data class Success(val number: ParsedNumber) : ParseOutcome()
        data class Diagnostic(val reason: String) : ParseOutcome()
        data object Empty : ParseOutcome()
    }

    // 检测手机号后紧跟“转/分机/ext/-”等分机引导符（用于判断是否正在扫分机号）
    private val EXT_HINT_REGEX = Regex(
        """(?<!\d)(1[3-9]\d{9})\s*(?:转|分机|分|ext\.?|[-—_~:,/])\s*(\d*)(\s*#?)""",
        RegexOption.IGNORE_CASE
    )

    // 兜底匹配“手机号 + 空白 + 数字 + #”
    private val HASH_EXT_REGEX = Regex(
        """(?<!\d)(1[3-9]\d{9})\s+(\d+)\s*#"""
    )

    // 普通 11 位中国大陆手机号（前后均不能紧挨数字，防误抓订单号/快递单号）
    private val PLAIN_PHONE_REGEX = Regex(
        """(?<!\d)(1[3-9]\d{9})(?!\d)"""
    )

    // 异常诊断用正则
    private val LONG_DIGITS_REGEX = Regex("""\d{7,}""")

    /**
     * 简化接口：仅返回解析成功的号码（用于兼容和单元测试）。
     */
    fun parse(rawText: String, config: ExtConfig = ExtConfig()): ParsedNumber? {
        return (analyze(rawText, config) as? ParseOutcome.Success)?.number
    }

    /**
     * 完整解析与异常分析。
     */
    fun analyze(rawText: String, config: ExtConfig = ExtConfig()): ParseOutcome {
        if (rawText.isBlank()) return ParseOutcome.Empty

        val normalized = normalize(rawText)

        // 1. 先检查是否带有明确分机引导词（转/分机/-等）
        EXT_HINT_REGEX.find(normalized)?.let { match ->
            val phone = match.groupValues[1]
            val extDigits = match.groupValues[2]
            return evaluateExtension(phone, extDigits, config)
        }

        // 2. 兜底检查“手机号 + 空格 + 数字 + #”
        HASH_EXT_REGEX.find(normalized)?.let { match ->
            val phone = match.groupValues[1]
            val extDigits = match.groupValues[2]
            return evaluateExtension(phone, extDigits, config)
        }

        // 3. 检查普通 11 位手机号（无分机引导词）
        PLAIN_PHONE_REGEX.find(normalized)?.let { match ->
            return ParseOutcome.Success(
                ParsedNumber(
                    phone = match.groupValues[1],
                    ext = null,
                    appendHash = config.appendHash
                )
            )
        }

        // 4. 未识别成功：分析具体异常原因
        return diagnoseFailure(normalized)
    }

    private fun evaluateExtension(
        phone: String,
        extDigits: String,
        config: ExtConfig
    ): ParseOutcome {
        if (extDigits.isEmpty()) {
            return ParseOutcome.Diagnostic(
                "已识别主号 $phone，未识别到 ${config.digitsLabel()} 分机号，请把右侧分机移入框内"
            )
        }

        val valid = if (config.digits == 0) {
            extDigits.length in 2..6
        } else {
            extDigits.length == config.digits
        }

        return if (valid) {
            ParseOutcome.Success(
                ParsedNumber(
                    phone = phone,
                    ext = extDigits,
                    appendHash = config.appendHash
                )
            )
        } else {
            ParseOutcome.Diagnostic(
                "分机号位数不符：当前设置 ${config.digitsLabel()}，识别到 ${extDigits.length} 位（$extDigits）"
            )
        }
    }

    private fun diagnoseFailure(normalized: String): ParseOutcome {
        val digitRuns = LONG_DIGITS_REGEX.findAll(normalized).map { it.value }.toList()
        if (digitRuns.isEmpty()) {
            val shortDigits = Regex("""\d+""").findAll(normalized).map { it.value }.toList()
            return if (shortDigits.isEmpty()) {
                ParseOutcome.Diagnostic("框内未检测到数字，请将电话号码对准扫描框")
            } else {
                ParseOutcome.Diagnostic("数字过短或被截断（仅识别到 ${shortDigits.maxOf { it.length }} 位），请微调距离或点击对焦")
            }
        }

        // 优先分析最像手机号的数字串（1 开头）
        val phoneLike = digitRuns.firstOrNull { it.startsWith("1") }
        if (phoneLike != null) {
            return when {
                phoneLike.length < 11 -> ParseOutcome.Diagnostic(
                    "手机号位数不足（仅识别到 ${phoneLike.length} 位：${phoneLike.take(6)}…），请微调角度或点击对焦"
                )
                phoneLike.length > 11 -> ParseOutcome.Diagnostic(
                    "号码位数过多（识别到 ${phoneLike.length} 位），可能与相邻数字粘连或为订单号"
                )
                else -> ParseOutcome.Diagnostic(
                    "11 位号码段不合法（${phoneLike.take(3)}… 不是有效手机号段）"
                )
            }
        }

        val firstRun = digitRuns.first()
        return ParseOutcome.Diagnostic(
            "识别到 ${firstRun.length} 位非手机号数字（${firstRun.take(4)}…），请对准 1 开头的手机号"
        )
    }

    private fun normalize(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when {
                ch in '０'..'９' -> sb.append((ch.code - '０'.code + '0'.code).toChar())
                ch == '＃' -> sb.append('#')
                ch == '\n' || ch == '\r' || ch == '\u3000' -> sb.append(' ')
                else -> sb.append(ch)
            }
        }
        // 处理手机号中间偶然出现的空格或短横线，例如 "138 0013 8000 转 123#"
        return Regex("""(?<!\d)(1[3-9]\d)[ -]?(\d{4})[ -]?(\d{4})(?!\d)""")
            .replace(sb.toString()) { m ->
                "${m.groupValues[1]}${m.groupValues[2]}${m.groupValues[3]}"
            }
    }
}
