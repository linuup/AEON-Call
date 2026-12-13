package com.aeon.call

/**
 * 解析“11位手机号 + 分机号”以及普通 11 位手机号的工具类。
 * 优先级严格保证：完整分机号 > 分机异常候选（可手动拨） > 普通 11 位手机号 > 异常诊断。
 * 内置热敏纸断针字符定向纠偏与跨行分机号合并能力。
 */
object NumberParser {

    /**
     * 分机号持久化配置。
     * @param digits 期望分机位数；0 表示不限（2~6位，默认通吃3位/4位分机）。
     * @param appendHash 拨号时分机末尾是否自动加 #，默认 true。
     */
    data class ExtConfig(
        val digits: Int = 0,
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

        private val cleanPhone: String get() = phone.filter { it.isDigit() }
        private val cleanExt: String? get() = ext?.filter { it.isDigit() }?.takeIf { it.isNotEmpty() }

        private fun hashSuffix(): String = if (appendHash) "#" else ""
        private fun encodedHashSuffix(): String = if (appendHash) "%23" else ""

        /** 用于弹窗/文本展示的清晰格式 */
        fun displayText(): String =
            if (cleanExt != null) "$cleanPhone 转 $cleanExt${hashSuffix()}" else cleanPhone

        /** 徽章短文本 */
        fun badgeText(): String =
            if (cleanExt != null) "转 $cleanExt${hashSuffix()}" else "直拨"

        /** 实际传入拨号盘的格式（可读形式） */
        fun dialReadable(mode: DialMode): String =
            if (cleanExt != null) "$cleanPhone${mode.separator}$cleanExt${hashSuffix()}" else cleanPhone

        /** 传入 tel: URI 的严格清洗编码格式（只含合法拨号字符，# 编码为 %23） */
        fun toTelUriString(mode: DialMode): String =
            if (cleanExt != null) {
                "tel:$cleanPhone${mode.separator}$cleanExt${encodedHashSuffix()}"
            } else {
                "tel:$cleanPhone"
            }
    }

    sealed class ParseOutcome {
        data class Success(val number: ParsedNumber) : ParseOutcome()

        /**
         * 识别未完全符合自动拨号规则时的诊断信息。
         * @param fallbackCandidate 若已提取出可拨打的候选号码（如分机位数不符但号码完整），允许用户手动一键拨打。
         */
        data class Diagnostic(
            val reason: String,
            val fallbackCandidate: ParsedNumber? = null
        ) : ParseOutcome()

        data object Empty : ParseOutcome()
    }

    // 规则1：手机号后紧跟明确分机引导符（支持跨行、兼容 OCR 把“转”误识为“专/传/砖/。”等）
    private val EXT_HINT_REGEX = Regex(
        """(?<!\d)(1[3-9]\d{9})\s*(?:转|专|传|砖|分机|分|ext\.?|[-—_~:,/.。])\s*(\d*)(\s*#?)""",
        RegexOption.IGNORE_CASE
    )

    // 规则2：手机号 + 少量非数字分隔（最多3个字符）+ 1~6位数字 + #
    private val HASH_EXT_REGEX = Regex(
        """(?<!\d)(1[3-9]\d{9})[^\d]{0,4}(\d{1,6})\s*#"""
    )

    // 规则3：手机号 + 空白 + 紧跟的 2~6 位独立分机数字（不带 #，兼容漏识“转”与“#”）
    private val SPACE_EXT_REGEX = Regex(
        """(?<!\d)(1[3-9]\d{9})[ \t]+(\d{2,6})(?!\d)"""
    )

    // 规则4：普通 11 位中国大陆手机号（前后均不能紧挨数字，防误抓订单号/快递单号）
    private val PLAIN_PHONE_REGEX = Regex(
        """(?<!\d)(1[3-9]\d{9})(?!\d)"""
    )

    private val LONG_DIGITS_REGEX = Regex("""\d{7,}""")

    // 脱敏星号手机号（如 186****3373、185****3373），解析前直接抹除，防止被误抓为分机号
    private val MASKED_PHONE_REGEX = Regex("""(?<!\d)1[3-9]\d\s*[\*＊xX]{2,6}\s*\d{2,4}(?!\d)""")

    // 热敏断针易混字符定向修复：匹配疑似 11 位手机号（含数字与少量易混字母）
    private val FUZZY_PHONE_REGEX = Regex(
        """(?<![0-9A-Za-z])([1Il|][3-9SB][0-9OoDQIl|SBZ]{9})(?![0-9A-Za-z])"""
    )

    // 热敏断针易混字符定向修复：匹配紧跟在“转/分机/-”后的 2~6 位疑似分机串
    private val FUZZY_EXT_AFTER_GUIDE_REGEX = Regex(
        """((?:转|专|传|砖|分机|分)\s*)([0-9OoDQIl|SBZ]{2,6})(?![0-9A-Za-z])"""
    )

    /**
     * 简化接口：仅返回解析成功的号码（用于兼容和单元测试）。
     */
    fun parse(rawText: String, config: ExtConfig = ExtConfig()): ParsedNumber? {
        return (analyze(rawText, config) as? ParseOutcome.Success)?.number
    }

    /**
     * 提取文本中所有不重复的合法号码（用于面单两行/多行号码场景）。
     */
    fun parseAll(rawText: String, config: ExtConfig = ExtConfig()): List<ParsedNumber> {
        if (rawText.isBlank()) return emptyList()
        val normalized = normalize(rawText)
        val results = LinkedHashMap<String, ParsedNumber>()
        val consumedRanges = mutableListOf<IntRange>()

        fun isOverlapping(range: IntRange): Boolean =
            consumedRanges.any { it.first <= range.last && range.first <= it.last }

        fun isValidExt(extDigits: String): Boolean =
            if (config.digits == 0) extDigits.length in 2..6 else extDigits.length == config.digits

        fun addMatch(phone: String, ext: String?, range: IntRange) {
            val item = ParsedNumber(phone = phone, ext = ext, appendHash = config.appendHash)
            val key = "${item.phone}#${item.ext ?: ""}"
            if (!results.containsKey(key)) {
                results[key] = item
            }
            consumedRanges.add(range)
        }

        for (m in EXT_HINT_REGEX.findAll(normalized)) {
            if (isOverlapping(m.range)) continue
            val phone = m.groupValues[1]
            val extDigits = m.groupValues[2]
            if (extDigits.isNotEmpty() && isValidExt(extDigits)) {
                addMatch(phone, extDigits, m.range)
            }
        }

        for (m in HASH_EXT_REGEX.findAll(normalized)) {
            if (isOverlapping(m.range)) continue
            val phone = m.groupValues[1]
            val extDigits = m.groupValues[2]
            if (isValidExt(extDigits)) {
                addMatch(phone, extDigits, m.range)
            }
        }

        for (m in SPACE_EXT_REGEX.findAll(normalized)) {
            if (isOverlapping(m.range)) continue
            val phone = m.groupValues[1]
            val extDigits = m.groupValues[2]
            if (isValidExt(extDigits)) {
                addMatch(phone, extDigits, m.range)
            }
        }

        for (m in PLAIN_PHONE_REGEX.findAll(normalized)) {
            if (isOverlapping(m.range)) continue
            addMatch(m.groupValues[1], null, m.range)
        }

        return results.values.take(4)
    }

    /**
     * 完整解析与异常分析：严格优先分机号，再兜底普通 11 位手机号。
     */
    fun analyze(rawText: String, config: ExtConfig = ExtConfig()): ParseOutcome {
        if (rawText.isBlank()) return ParseOutcome.Empty

        val normalized = normalize(rawText)

        EXT_HINT_REGEX.find(normalized)?.let { match ->
            val phone = match.groupValues[1]
            val extDigits = match.groupValues[2]
            return evaluateExtension(phone, extDigits, config, strictGuide = true)
        }

        HASH_EXT_REGEX.find(normalized)?.let { match ->
            val phone = match.groupValues[1]
            val extDigits = match.groupValues[2]
            return evaluateExtension(phone, extDigits, config, strictGuide = true)
        }

        SPACE_EXT_REGEX.find(normalized)?.let { match ->
            val phone = match.groupValues[1]
            val extDigits = match.groupValues[2]
            val matchesConfiguredLength = if (config.digits == 0) {
                extDigits.length in 2..6
            } else {
                extDigits.length == config.digits
            }
            if (matchesConfiguredLength) {
                return ParseOutcome.Success(
                    ParsedNumber(
                        phone = phone,
                        ext = extDigits,
                        appendHash = config.appendHash
                    )
                )
            }
        }

        PLAIN_PHONE_REGEX.find(normalized)?.let { match ->
            return ParseOutcome.Success(
                ParsedNumber(
                    phone = match.groupValues[1],
                    ext = null,
                    appendHash = config.appendHash
                )
            )
        }

        return diagnoseFailure(normalized)
    }

    private fun evaluateExtension(
        phone: String,
        extDigits: String,
        config: ExtConfig,
        strictGuide: Boolean
    ): ParseOutcome {
        if (extDigits.isEmpty()) {
            return ParseOutcome.Diagnostic(
                reason = "已识别主号 $phone，未识别到 ${config.digitsLabel()} 分机号（可手动直接拨打主号）",
                fallbackCandidate = ParsedNumber(phone = phone, ext = null, appendHash = config.appendHash)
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
            val candidate = if (strictGuide) {
                ParsedNumber(phone = phone, ext = extDigits, appendHash = config.appendHash)
            } else {
                ParsedNumber(phone = phone, ext = null, appendHash = config.appendHash)
            }
            ParseOutcome.Diagnostic(
                reason = "分机号位数不符：当前设置 ${config.digitsLabel()}，识别到 ${extDigits.length} 位（$extDigits），可手动拨打或调整设置",
                fallbackCandidate = candidate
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
        var text = sb.toString()

        // 0. 彻底抹除带星号的脱敏手机号（如 186****3373 / 185****3373），防止其前 3 位被误当成分机号
        text = MASKED_PHONE_REGEX.replace(text, " ")

        // 1. 针对热敏断针导致的疑似手机号字母误识做定向纠偏（至少含 7 位纯数字，绝不误伤普通英文单词）
        text = FUZZY_PHONE_REGEX.replace(text) { m ->
            val raw = m.groupValues[1]
            val digitCount = raw.count { it.isDigit() }
            if (digitCount >= 7) mapConfusableToDigits(raw) else raw
        }

        // 2. 针对紧跟在“转/分机”后的热敏断针分机号做定向纠偏（至少含 1 位纯数字）
        text = FUZZY_EXT_AFTER_GUIDE_REGEX.replace(text) { m ->
            val prefix = m.groupValues[1]
            val rawExt = m.groupValues[2]
            if (rawExt.any { it.isDigit() }) {
                prefix + mapConfusableToDigits(rawExt)
            } else {
                m.value
            }
        }

        // 3. 合并手机号内部偶发空格或短横线，例如 "138 0013 8000 转 123#"
        return Regex("""(?<!\d)(1[3-9]\d)[ -]?(\d{4})[ -]?(\d{4})(?!\d)""")
            .replace(text) { m ->
                "${m.groupValues[1]}${m.groupValues[2]}${m.groupValues[3]}"
            }
    }

    private fun mapConfusableToDigits(token: String): String {
        val out = StringBuilder(token.length)
        for (ch in token) {
            when (ch) {
                'O', 'o', 'D', 'Q' -> out.append('0')
                'I', 'l', '|' -> out.append('1')
                'Z' -> out.append('2')
                'S' -> out.append('5')
                'B' -> out.append('8')
                ' ' -> Unit
                else -> out.append(ch)
            }
        }
        return out.toString()
    }
}
