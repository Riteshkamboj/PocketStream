package com.pocketstream.app.server

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class WebSocketHandlerTest {

    @Test
    fun computesRfc6455AcceptKeyCorrectly() {
        val accept = WebSocketHandler.computeAcceptKey("dGhlIHNhbXBsZSBub25jZQ==")
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", accept)
    }

    @Test
    fun roundTripsUnmaskedAndMaskedTextFrames() {
        val out = ByteArrayOutputStream()
        val msg = """{"type":"SYNC_PING","clientTs":12345}"""
        WebSocketHandler.writeText(out, msg)

        val frame = WebSocketHandler.readFrame(ByteArrayInputStream(out.toByteArray()))
        assertNotNull(frame)
        assertEquals(WebSocketHandler.OPCODE_TEXT, frame!!.opcode)
        assertEquals(msg, frame.text)

        // Now test masked client frame decoding
        val raw = "hello".toByteArray(StandardCharsets.UTF_8)
        val mask = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val maskedFrame = ByteArrayOutputStream()
        maskedFrame.write(0x81) // FIN + TEXT
        maskedFrame.write(0x80 or raw.size) // MASKED + len
        maskedFrame.write(mask)
        for (i in raw.indices) {
            maskedFrame.write(raw[i].toInt() xor mask[i % 4].toInt())
        }
        val decoded = WebSocketHandler.readFrame(ByteArrayInputStream(maskedFrame.toByteArray()))
        assertEquals("hello", decoded!!.text)
    }
}
