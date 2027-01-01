package com.pocketstream.app.server

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProtocolContractTest {

    @Test
    fun remoteCommandEnvelopeSerializesCorrectly() {
        val cmd = JSONObject()
            .put("action", "SET_AUDIO_TARGET")
            .put("audioOutputTarget", "ANDROID_HOST")
        val envelope = JSONObject()
            .put("type", "COMMAND")
            .put("sessionId", "web-pc-01")
            .put("payload", cmd)

        val parsed = JSONObject(envelope.toString())
        assertEquals("COMMAND", parsed.getString("type"))
        assertEquals("web-pc-01", parsed.getString("sessionId"))
        assertEquals("SET_AUDIO_TARGET", parsed.getJSONObject("payload").getString("action"))
        assertEquals("ANDROID_HOST", parsed.getJSONObject("payload").getString("audioOutputTarget"))
    }
}
