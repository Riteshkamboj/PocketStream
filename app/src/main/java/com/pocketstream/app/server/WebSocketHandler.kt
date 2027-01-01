package com.pocketstream.app.server

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

/**
 * Pure-Kotlin RFC 6455 WebSocket framing & handshake helper (0 KB external dependencies).
 */
object WebSocketHandler {
    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    const val OPCODE_CONTINUATION = 0x0
    const val OPCODE_TEXT = 0x1
    const val OPCODE_BINARY = 0x2
    const val OPCODE_CLOSE = 0x8
    const val OPCODE_PING = 0x9
    const val OPCODE_PONG = 0xA

    data class Frame(
        val fin: Boolean,
        val opcode: Int,
        val payload: ByteArray
    ) {
        val text: String get() = String(payload, StandardCharsets.UTF_8)
    }

    fun computeAcceptKey(secWebSocketKey: String): String {
        val concat = secWebSocketKey.trim() + WS_GUID
        val sha1 = MessageDigest.getInstance("SHA-1")
            .digest(concat.toByteArray(StandardCharsets.UTF_8))
        return Base64.getEncoder().encodeToString(sha1)
    }

    fun buildHandshakeResponse(secWebSocketKey: String): ByteArray {
        val accept = computeAcceptKey(secWebSocketKey)
        val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        return resp.toByteArray(StandardCharsets.US_ASCII)
    }

    @Throws(IOException::class)
    fun readFrame(input: InputStream, maxPayloadBytes: Int = 256 * 1024): Frame? {
        val b0 = input.read()
        if (b0 == -1) return null
        val b1 = input.read()
        if (b1 == -1) throw EOFException("Unexpected EOF in WebSocket header")

        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var payloadLen = (b1 and 0x7F).toLong()

        if (payloadLen == 126L) {
            val lenBytes = readExact(input, 2)
            payloadLen = (((lenBytes[0].toInt() and 0xFF) shl 8) or (lenBytes[1].toInt() and 0xFF)).toLong()
        } else if (payloadLen == 127L) {
            val lenBytes = readExact(input, 8)
            payloadLen = 0L
            for (i in 0 until 8) {
                payloadLen = (payloadLen shl 8) or (lenBytes[i].toInt() and 0xFF).toLong()
            }
        }

        if (payloadLen < 0 || payloadLen > maxPayloadBytes) {
            throw IOException("WebSocket payload exceeds limit: $payloadLen")
        }

        val maskKey = if (masked) readExact(input, 4) else null
        val payload = readExact(input, payloadLen.toInt())

        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }

        return Frame(fin = fin, opcode = opcode, payload = payload)
    }

    @Throws(IOException::class)
    fun writeFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
        val len = payload.size
        val header = when {
            len <= 125 -> byteArrayOf(
                (0x80 or (opcode and 0x0F)).toByte(),
                len.toByte()
            )
            len <= 65535 -> byteArrayOf(
                (0x80 or (opcode and 0x0F)).toByte(),
                126.toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
            else -> byteArrayOf(
                (0x80 or (opcode and 0x0F)).toByte(),
                127.toByte(),
                0, 0, 0, 0,
                ((len ushr 24) and 0xFF).toByte(),
                ((len ushr 16) and 0xFF).toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
        }
        synchronized(output) {
            output.write(header)
            if (payload.isNotEmpty()) {
                output.write(payload)
            }
            output.flush()
        }
    }

    fun writeText(output: OutputStream, text: String) {
        writeFrame(output, OPCODE_TEXT, text.toByteArray(StandardCharsets.UTF_8))
    }

    fun writePong(output: OutputStream, payload: ByteArray) {
        writeFrame(output, OPCODE_PONG, payload)
    }

    fun writeClose(output: OutputStream) {
        runCatching { writeFrame(output, OPCODE_CLOSE, ByteArray(0)) }
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buf, offset, count - offset)
            if (read == -1) throw EOFException("Unexpected EOF reading $count bytes")
            offset += read
        }
        return buf
    }
}
