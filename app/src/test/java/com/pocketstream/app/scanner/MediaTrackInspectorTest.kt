package com.pocketstream.app.scanner

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaTrackInspectorTest {

    @Test
    fun mapsCommonAudioLanguageCodes() {
        assertEquals("Hindi", MediaTrackInspector.friendlyLanguage("hin"))
        assertEquals("Hindi", MediaTrackInspector.friendlyLanguage("hi"))
        assertEquals("English", MediaTrackInspector.friendlyLanguage("eng"))
        assertEquals("English", MediaTrackInspector.friendlyLanguage("en"))
        assertEquals("Tamil", MediaTrackInspector.friendlyLanguage("tam"))
        assertEquals("Default", MediaTrackInspector.friendlyLanguage("und"))
        assertEquals("Unknown", MediaTrackInspector.friendlyLanguage(null))
    }
}
