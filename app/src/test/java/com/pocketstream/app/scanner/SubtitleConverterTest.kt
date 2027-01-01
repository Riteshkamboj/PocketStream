package com.pocketstream.app.scanner

import org.junit.Assert.*
import org.junit.Test

class SubtitleConverterTest {

    @Test
    fun convertsSrtToWebVtt() {
        val srt = """
            1
            00:00:01,500 --> 00:00:04,200
            <i>Hello</i> world!

            2
            00:01:05,000 --> 00:01:08,500
            Second line
        """.trimIndent()

        val vtt = SubtitleConverter.toWebVtt(srt, "srt")
        assertTrue(vtt.startsWith("WEBVTT"))
        assertTrue(vtt.contains("00:00:01.500 --> 00:00:04.200"))
        assertTrue(vtt.contains("Hello world!"))
        assertTrue(vtt.contains("00:01:05.000 --> 00:01:08.500"))
    }

    @Test
    fun parsesAssAndStripsOverrideTags() {
        val ass = """
            [Script Info]
            Title: Sample

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:10.50,0:00:14.25,Default,,0,0,0,,{\pos(320,240)}Line one\NLine two
        """.trimIndent()

        val cues = SubtitleConverter.parseCues(ass, "ass")
        assertEquals(1, cues.size)
        assertEquals(10_500L, cues[0].startMs)
        assertEquals(14_250L, cues[0].endMs)
        assertEquals("Line one\nLine two", cues[0].text)
    }
}
