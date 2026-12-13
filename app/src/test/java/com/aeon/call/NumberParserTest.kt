package com.aeon.call

import com.aeon.call.NumberParser.ExtConfig
import com.aeon.call.NumberParser.ParseOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NumberParserTest {

    @Test
    fun parseStandardFormatWithZhuanAndHash() {
        val result = NumberParser.parse("联系电话：13800138000 转 123# 请尽快联系")
        assertEquals(NumberParser.ParsedNumber("13800138000", "123", true), result)
        assertEquals(
            "tel:13800138000,,123%23",
            result?.toTelUriString(NumberParser.DialMode.AUTO_4S)
        )
    }

    @Test
    fun parseRealAeonReceiptWithMultilineFourDigitExt() {
        val receipt = """
            门店名称: 永旺经开店
            订单编号: 3711495015077229
            总件数: 2 实付: 82.50
            黄**
            186****3373
            客户隐私号:13072704676转
            2049
        """.trimIndent()
        val result = NumberParser.parse(receipt)
        assertEquals(NumberParser.ParsedNumber("13072704676", "2049", true), result)
        assertEquals(
            "tel:13072704676,,2049%23",
            result?.toTelUriString(NumberParser.DialMode.AUTO_4S)
        )
    }

    @Test
    fun fixThermalBrokenNeedleConfusableLetters() {
        val result = NumberParser.parse("客户隐私号:13O72704676转\n2O49")
        assertEquals(NumberParser.ParsedNumber("13072704676", "2049", true), result)
    }

    @Test
    fun ignoreMaskedPhoneNumberEvenBelowPrivacyNumber() {
        val outcome = NumberParser.analyze("客户隐私号:13072704676转\n185****3373")
        assertTrue(outcome is ParseOutcome.Diagnostic)
        val diag = outcome as ParseOutcome.Diagnostic
        assertEquals("13072704676", diag.fallbackCandidate?.phone)
        assertNull(diag.fallbackCandidate?.ext)
    }

    @Test
    fun parseAutoDigitsPrioritizesExtensionOverPlainPhone() {
        val config = ExtConfig(digits = 0, appendHash = true)
        val res1 = NumberParser.parse("13800138000 1234", config)
        assertEquals(NumberParser.ParsedNumber("13800138000", "1234", true), res1)

        val res2 = NumberParser.parse("13800138000 专 567#", config)
        assertEquals(NumberParser.ParsedNumber("13800138000", "567", true), res2)
    }

    @Test
    fun parsePhoneWithChinesePeriodProvidesDialableFallback() {
        val outcome = NumberParser.analyze("13800138000。", ExtConfig(digits = 3, appendHash = true))
        assertTrue(outcome is ParseOutcome.Diagnostic)
        val fallback = (outcome as ParseOutcome.Diagnostic).fallbackCandidate
        assertNotNull(fallback)
        assertEquals("13800138000", fallback?.phone)
        assertEquals("tel:13800138000", fallback?.toTelUriString(NumberParser.DialMode.AUTO_4S))
    }

    @Test
    fun parsePhoneWithPeriodAndExtRecognizesExtension() {
        val result = NumberParser.parse("13800138000。123#", ExtConfig(digits = 3, appendHash = true))
        assertEquals(NumberParser.ParsedNumber("13800138000", "123", true), result)
    }

    @Test
    fun parseCustomFourDigitExtensionWithoutHash() {
        val config = ExtConfig(digits = 4, appendHash = false)
        val result = NumberParser.parse("13912345678 转 8088", config)
        assertEquals(NumberParser.ParsedNumber("13912345678", "8088", false), result)
        assertEquals(
            "tel:13912345678,,8088",
            result?.toTelUriString(NumberParser.DialMode.AUTO_4S)
        )
    }

    @Test
    fun diagnoseExtensionDigitMismatchProvidesManualDialFallback() {
        val outcome = NumberParser.analyze("13800138000 转 12", ExtConfig(digits = 3, appendHash = true))
        assertTrue(outcome is ParseOutcome.Diagnostic)
        val diag = outcome as ParseOutcome.Diagnostic
        assertTrue(diag.reason.contains("分机号位数不符"))
        assertEquals(NumberParser.ParsedNumber("13800138000", "12", true), diag.fallbackCandidate)
    }

    @Test
    fun diagnoseShortPhoneNumber() {
        val outcome = NumberParser.analyze("电话 1380013800")
        assertTrue(outcome is ParseOutcome.Diagnostic)
        assertTrue((outcome as ParseOutcome.Diagnostic).reason.contains("手机号位数不足"))
    }

    @Test
    fun parsePlainMobilePhoneWithoutExtension() {
        val result = NumberParser.parse("收货人 张三 137 6666 8888 永旺超市")
        assertEquals(NumberParser.ParsedNumber("13766668888", null, true), result)
        assertEquals(
            "tel:13766668888",
            result?.toTelUriString(NumberParser.DialMode.AUTO_4S)
        )
    }

    @Test
    fun ignoreLongOrderNumbersAndUnrelatedNumbers() {
        assertNull(NumberParser.parse("订单号 1380013800012345 金额 123"))
        assertNull(NumberParser.parse("订单号 202612120001 金额 123"))
    }

    @Test
    fun parseAllExtractsTwoLinesOfNumbersWithoutDuplicates() {
        val text = "收件人 13800138000 转 123#\n备用电话 13912345678"
        val list = NumberParser.parseAll(text, ExtConfig(digits = 0, appendHash = true))
        assertEquals(2, list.size)
        assertEquals(NumberParser.ParsedNumber("13800138000", "123", true), list[0])
        assertEquals(NumberParser.ParsedNumber("13912345678", null, true), list[1])
    }

    @Test
    fun parseAllExtractsTwoDifferentExtensionsOnSamePhone() {
        val text = "13800138000 转 123#\n13800138000 转 456#"
        val list = NumberParser.parseAll(text, ExtConfig(digits = 0, appendHash = true))
        assertEquals(2, list.size)
        assertEquals("123", list[0].ext)
        assertEquals("456", list[1].ext)
    }
}
