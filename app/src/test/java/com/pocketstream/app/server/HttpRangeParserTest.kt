package com.pocketstream.app.server

import org.junit.Assert.*
import org.junit.Test

class HttpRangeParserTest {

    @Test
    fun parsesOpenEndedRange() {
        val res = HttpRangeParser.parse("bytes=100-", 1000L)
        assertTrue(res is HttpRangeParser.ParseResult.ValidRange)
        val range = (res as HttpRangeParser.ParseResult.ValidRange).range
        assertEquals(100L, range.start)
        assertEquals(999L, range.end)
        assertEquals(900L, range.contentLength)
        assertEquals("bytes 100-999/1000", range.toContentRangeHeader())
    }

    @Test
    fun parsesBoundedAndClampedRange() {
        val res = HttpRangeParser.parse("bytes=50-5000", 1000L)
        val range = (res as HttpRangeParser.ParseResult.ValidRange).range
        assertEquals(50L, range.start)
        assertEquals(999L, range.end)
        assertEquals(950L, range.contentLength)
    }

    @Test
    fun parsesSuffixRange() {
        val res = HttpRangeParser.parse("bytes=-250", 1000L)
        val range = (res as HttpRangeParser.ParseResult.ValidRange).range
        assertEquals(750L, range.start)
        assertEquals(999L, range.end)
        assertEquals(250L, range.contentLength)
    }

    @Test
    fun rejectsOutOfBoundsRange() {
        val res = HttpRangeParser.parse("bytes=1000-1200", 1000L)
        assertTrue(res is HttpRangeParser.ParseResult.InvalidRange)
    }
}
