package com.pocketstream.app.playback

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Streams a specific audio track (e.g. Track 0 English, Track 1 Hindi) from a media file
 * to a browser <audio> element.
 * - For AAC tracks: demuxes frames and prepends 7-byte ADTS headers (audio/aac) with zero re-encoding.
 * - For other codecs (AC3, EAC3, DTS, Vorbis, Opus, MP3): decodes to PCM and streams WAV (audio/wav),
 *   deferring WAV header emission until INFO_OUTPUT_FORMAT_CHANGED so sampleRate/channels match exactly.
 */
object AudioStreamExtractor {

    private val aacSampleRates = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000,
        24000, 22050, 16000, 12000, 11025, 8000, 7350
    )

    fun streamAudioOnly(
        context: Context,
        uri: Uri,
        startSeconds: Double,
        audioOrderIndex: Int = 0,
        isConnectionAlive: () -> Boolean,
        writeHttpHeaders: (contentType: String) -> Unit,
        output: OutputStream
    ) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val audioTracks = mutableListOf<Pair<Int, MediaFormat>>()
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTracks += i to fmt
                }
            }
            if (audioTracks.isEmpty()) return

            val chosen = audioTracks.getOrElse(audioOrderIndex.coerceAtLeast(0)) { audioTracks.first() }
            val trackIdx = chosen.first
            val format = chosen.second

            extractor.selectTrack(trackIdx)
            val startUs = (startSeconds * 1_000_000.0).toLong().coerceAtLeast(0L)
            if (startUs > 0) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }

            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true)) {
                streamAacAsAdts(extractor, format, writeHttpHeaders, output, isConnectionAlive)
            } else {
                streamDecodedAsWav(extractor, format, mime, writeHttpHeaders, output, isConnectionAlive)
            }
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun streamAacAsAdts(
        extractor: MediaExtractor,
        format: MediaFormat,
        writeHttpHeaders: (String) -> Unit,
        output: OutputStream,
        isConnectionAlive: () -> Boolean
    ) {
        writeHttpHeaders("audio/aac")
        val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val profile = if (format.containsKey(MediaFormat.KEY_AAC_PROFILE)) {
            format.getInteger(MediaFormat.KEY_AAC_PROFILE)
        } else 2
        val freqIdx = aacSampleRates.indexOfFirst { it == sampleRate }.let { if (it >= 0) it else 4 }

        val frameBuf = ByteBuffer.allocate(256 * 1024)
        val adtsHeader = ByteArray(7)

        while (isConnectionAlive()) {
            frameBuf.clear()
            val sampleSize = extractor.readSampleData(frameBuf, 0)
            if (sampleSize < 0) break

            val packetLen = sampleSize + 7
            buildAdtsHeader(adtsHeader, profile, freqIdx, channels, packetLen)
            output.write(adtsHeader)
            val payload = ByteArray(sampleSize)
            frameBuf.position(0)
            frameBuf.get(payload)
            output.write(payload)

            if (!extractor.advance()) break
        }
        output.flush()
    }

    private fun buildAdtsHeader(
        header: ByteArray,
        profile: Int,
        freqIdx: Int,
        channels: Int,
        packetLen: Int
    ) {
        val objType = (profile - 1).coerceIn(0, 3)
        header[0] = 0xFF.toByte()
        header[1] = 0xF1.toByte()
        header[2] = (((objType shl 6) + (freqIdx shl 2) + (channels shr 2)) and 0xFF).toByte()
        header[3] = ((((channels and 3) shl 6) + (packetLen shr 11)) and 0xFF).toByte()
        header[4] = ((packetLen and 0x7FF) shr 3).toByte()
        header[5] = ((((packetLen and 7) shl 5) + 0x1F) and 0xFF).toByte()
        header[6] = 0xFC.toByte()
    }

    private fun streamDecodedAsWav(
        extractor: MediaExtractor,
        format: MediaFormat,
        mime: String,
        writeHttpHeaders: (String) -> Unit,
        output: OutputStream,
        isConnectionAlive: () -> Boolean
    ) {
        val codec = MediaCodec.createDecoderByType(mime)
        var wavHeaderSent = false
        var outPcmEncoding = AudioFormat.ENCODING_PCM_16BIT

        fun ensureWavHeader(outFmt: MediaFormat) {
            if (wavHeaderSent) return
            wavHeaderSent = true
            val sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            outPcmEncoding = if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else AudioFormat.ENCODING_PCM_16BIT
            writeHttpHeaders("audio/wav")
            // Always emit standard 16-bit PCM WAV for maximum browser <audio> compatibility
            output.write(buildStreamingWavHeader(sampleRate, channels, 16))
            output.flush()
        }

        try {
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var sawInEos = false
            var sawOutEos = false

            while (isConnectionAlive() && !sawOutEos) {
                if (!sawInEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx) ?: continue
                        val size = extractor.readSampleData(inBuf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    ensureWavHeader(codec.outputFormat)
                } else if (outIdx >= 0) {
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        ensureWavHeader(codec.outputFormat)
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            if (outPcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                val floatBuf = outBuf.order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                                val pcm16 = ByteBuffer.allocate(floatBuf.remaining() * 2).order(ByteOrder.LITTLE_ENDIAN)
                                while (floatBuf.hasRemaining()) {
                                    val s = (floatBuf.get().coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                                    pcm16.putShort(s)
                                }
                                output.write(pcm16.array())
                            } else {
                                val bytes = ByteArray(info.size)
                                outBuf.get(bytes)
                                output.write(bytes)
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        sawOutEos = true
                    }
                }
            }
            output.flush()
        } finally {
            runCatching {
                codec.stop()
                codec.release()
            }
        }
    }

    private fun buildStreamingWavHeader(sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = (channels * bitsPerSample / 8).toShort()
        val unknownLen = 0x7FFF_FFFF
        val bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray())
        bb.putInt(unknownLen)
        bb.put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray())
        bb.putInt(16)
        bb.putShort(1) // PCM
        bb.putShort(channels.toShort())
        bb.putInt(sampleRate)
        bb.putInt(byteRate)
        bb.putShort(blockAlign)
        bb.putShort(bitsPerSample.toShort())
        bb.put("data".toByteArray())
        bb.putInt(unknownLen - 36)
        return bb.array()
    }
}
