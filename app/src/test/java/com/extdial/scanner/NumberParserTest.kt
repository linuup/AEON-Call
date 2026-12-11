package com.extdial.scanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NumberParserTest {

    @Test
    fun parseStandardFormatWithZhuanAndHash() {
        val result = NumberParser.parse("联系电话：13800138000 转 123# 请尽快联系")
        assertEquals(NumberParser.ParsedNumber("13800138000", "123"), result)
        assertEquals(
            "tel:13800138000,,123%23",
            result?.toTelUriString(NumberParser.DialMode.AUTO_4S)
        )
    }

    @Test
    fun parseWithoutSpacesOrHash() {
        val result = NumberParser.parse("13912345678转089")
        assertEquals(NumberParser.ParsedNumber("13912345678", "089"), result)
    }

    @Test
    fun parseMultilineAndSpacedPhone() {
        val result = NumberParser.parse("138 0013 8000\n转 456＃")
        assertEquals(NumberParser.ParsedNumber("13800138000", "456"), result)
    }

    @Test
    fun ignoreUnrelatedNumbers() {
        assertNull(NumberParser.parse("订单号 202612120001 金额 123"))
    }
}
