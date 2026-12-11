package com.extdial.scanner

/**
 * 解析“11位手机号 + 转 + 3位分机号#”的工具类。
 */
object NumberParser {

    enum class DialMode(val separator: String, val label: String) {
        AUTO_2S(",", "自动2秒 (,)"),
        AUTO_4S(",,", "自动4秒 (,,)"),
        AUTO_6S(",,,", "自动6秒 (,,,)"),
        WAIT_CONFIRM(";", "手动确认 (;)")
    }

    data class ParsedNumber(
        val phone: String,
        val ext: String
    ) {
        /** 用于界面展示的清晰格式 */
        fun displayText(): String = "$phone  转 $ext#"

        /** 实际传入拨号盘的格式（可读形式） */
        fun dialReadable(mode: DialMode): String = "$phone${mode.separator}$ext#"

        /** 传入 tel: URI 的编码格式（# 必须编码为 %23，否则安卓会截断） */
        fun toTelUriString(mode: DialMode): String = "tel:$phone${mode.separator}$ext%23"
    }

    // 规则1：优先匹配带明确分隔词/符号的格式（如“13800138000 转 123#”、“13800138000-123#”）
    private val PRIMARY_REGEX = Regex(
        """(1[3-9]\d{9})\s*(?:转|分机|分|ext\.?|[-—_~:,/])\s*(\d{3})\s*#?""",
        RegexOption.IGNORE_CASE
    )

    // 规则2：兜底匹配“手机号 + 空白/换行 + 3位数字 + #”（要求带#，避免误抓无关数字）
    private val FALLBACK_REGEX = Regex(
        """(1[3-9]\d{9})\s+(\d{3})\s*#"""
    )

    /**
     * 规范化 OCR 文本并尝试提取手机号与 3 位分机号。
     */
    fun parse(rawText: String): ParsedNumber? {
        if (rawText.isBlank()) return null

        val normalized = normalize(rawText)

        PRIMARY_REGEX.find(normalized)?.let { match ->
            return ParsedNumber(
                phone = match.groupValues[1],
                ext = match.groupValues[2]
            )
        }

        FALLBACK_REGEX.find(normalized)?.let { match ->
            return ParsedNumber(
                phone = match.groupValues[1],
                ext = match.groupValues[2]
            )
        }

        return null
    }

    private fun normalize(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when {
                // 全角数字转半角
                ch in '０'..'９' -> sb.append((ch.code - '０'.code + '0'.code).toChar())
                // 全角井号转半角
                ch == '＃' -> sb.append('#')
                // 换行和全角空格统一成普通空格
                ch == '\n' || ch == '\r' || ch == '\u3000' -> sb.append(' ')
                else -> sb.append(ch)
            }
        }
        // 处理手机号中间偶然出现的空格或短横线，例如 "138 0013 8000 转 123#"
        val collapsedPhone = Regex("""(1[3-9]\d)[ -]?(\d{4})[ -]?(\d{4})""")
            .replace(sb.toString()) { m ->
                "${m.groupValues[1]}${m.groupValues[2]}${m.groupValues[3]}"
            }
        return collapsedPhone
    }
}
