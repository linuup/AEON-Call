package com.aeon.call

import com.aeon.call.NumberParser.ExtConfig
import com.aeon.call.NumberParser.ParseOutcome
import org.junit.Assert.assertEquals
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
    fun diagnoseExtensionDigitMismatchDoesNotFallbackToPlainPhone() {
        val outcome = NumberParser.analyze("13800138000 转 12", ExtConfig(digits = 3, appendHash = true))
        assertTrue(outcome is ParseOutcome.Diagnostic)
        assertTrue((outcome as ParseOutcome.Diagnostic).reason.contains("分机号位数不符"))
    }

    @Test
    fun diagnoseShortPhoneNumber() {
        val outcome = NumberParser.analyze("电话 1380013800")
        assertTrue(outcome is ParseOutcome.Diagnostic)
        assertTrue((outcome as ParseOutcome.Diagnostic).reason.contains("手机号位数不足"))
    }

    @Test
    fun diagnoseTooLongPhoneNumber() {
        val outcome = NumberParser.analyze("订单号 1380013800012345")
        assertTrue(outcome is ParseOutcome.Diagnostic)
        assertTrue((outcome as ParseOutcome.Diagnostic).reason.contains("号码位数过多"))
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
}
