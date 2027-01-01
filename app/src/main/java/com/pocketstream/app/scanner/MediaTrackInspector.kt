package com.pocketstream.app.scanner

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.pocketstream.app.model.AudioTrackInfo
import com.pocketstream.app.model.SubtitleTrack
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * Inspects local media files via Android's MediaExtractor to discover:
 * - Multiple audio tracks (e.g., Hindi, English, Commentary) with language & codec labels.
 * - Embedded text subtitle tracks (SRT, WebVTT, ASS/SSA) and converts them to WebVTT on demand.
 */
object MediaTrackInspector {

    private val isoLanguageNames = mapOf(
        "en" to "English", "eng" to "English",
        "hi" to "Hindi", "hin" to "Hindi",
        "ta" to "Tamil", "tam" to "Tamil",
        "te" to "Telugu", "tel" to "Telugu",
        "ml" to "Malayalam", "mal" to "Malayalam",
        "kn" to "Kannada", "kan" to "Kannada",
        "bn" to "Bengali", "ben" to "Bengali",
        "mr" to "Marathi", "mar" to "Marathi",
        "pa" to "Punjabi", "pan" to "Punjabi",
        "gu" to "Gujarati", "guj" to "Gujarati",
        "ur" to "Urdu", "urd" to "Urdu",
        "ja" to "Japanese", "jpn" to "Japanese",
        "ko" to "Korean", "kor" to "Korean",
        "es" to "Spanish", "spa" to "Spanish",
        "fr" to "French", "fre" to "French", "fra" to "French",
        "de" to "German", "ger" to "German", "deu" to "German",
        "it" to "Italian", "ita" to "Italian",
        "pt" to "Portuguese", "por" to "Portuguese",
        "ru" to "Russian", "rus" to "Russian",
        "zh" to "Chinese", "chi" to "Chinese", "zho" to "Chinese",
        "ar" to "Arabic", "ara" to "Arabic",
        "und" to "Default"
    )

    fun friendlyLanguage(code: String?): String {
        val clean = code?.trim()?.lowercase()?.ifBlank { null } ?: return "Unknown"
        return isoLanguageNames[clean] ?: clean.uppercase()
    }

    fun listAudioTracks(context: Context, uri: Uri): List<AudioTrackInfo> {
        val tracks = mutableListOf<AudioTrackInfo>()
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            var audioOrder = 0
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("audio/")) continue

                val langCode = runCatching { fmt.getString(MediaFormat.KEY_LANGUAGE) }.getOrNull() ?: "und"
                val langName = friendlyLanguage(langCode)
                val channels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else 2
                val chLabel = when (channels) {
                    1 -> "Mono"
                    2 -> "Stereo"
                    6 -> "5.1"
                    8 -> "7.1"
                    else -> "${channels}ch"
                }
                val codecShort = mime.substringAfter('/').uppercase()
                    .replace("MP4A-LATM", "AAC")
                    .replace("MPEG", "MP3")
                val label = "Track ${audioOrder + 1}: $langName ($chLabel $codecShort)"
                tracks += AudioTrackInfo(
                    index = audioOrder,
                    extractorTrackIndex = i,
                    language = langName,
                    label = label,
                    codec = mime,
                    channels = channels
                )
                audioOrder++
            }
        } catch (_: Exception) {
        } finally {
            runCatching { extractor.release() }
        }
        return tracks
    }

    fun listEmbeddedSubtitles(context: Context, mediaId: Long, uri: Uri): List<SubtitleTrack> {
        val subs = mutableListOf<SubtitleTrack>()
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            var subOrder = 0
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME)?.lowercase() ?: continue
                val formatName = when {
                    mime.contains("subrip") || mime == "text/plain" -> "srt"
                    mime.contains("vtt") -> "vtt"
                    mime.contains("ssa") -> "ssa"
                    mime.contains("ass") -> "ass"
                    else -> continue
                }
                val langCode = runCatching { fmt.getString(MediaFormat.KEY_LANGUAGE) }.getOrNull() ?: "und"
                val langName = friendlyLanguage(langCode)
                subOrder++
                subs += SubtitleTrack(
                    mediaId = mediaId,
                    uri = "embedded://$i",
                    displayName = "Embedded #$subOrder: $langName ($formatName)",
                    language = langName,
                    format = formatName
                )
            }
        } catch (_: Exception) {
        } finally {
            runCatching { extractor.release() }
        }
        return subs
    }

    fun extractEmbeddedSubtitleCues(
        context: Context,
        mediaUri: Uri,
        extractorTrackIndex: Int,
        format: String
    ): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, mediaUri, null)
            if (extractorTrackIndex !in 0 until extractor.trackCount) return emptyList()
            extractor.selectTrack(extractorTrackIndex)
            val buf = ByteBuffer.allocate(64 * 1024)
            while (true) {
                buf.clear()
                val size = extractor.readSampleData(buf, 0)
                if (size < 0) break
                val startMs = (extractor.sampleTime / 1000L).coerceAtLeast(0L)
                val bytes = ByteArray(size)
                buf.position(0)
                buf.get(bytes)
                val rawText = String(bytes, StandardCharsets.UTF_8)
                val cleaned = cleanEmbeddedLine(rawText, format)
                if (cleaned.isNotEmpty()) {
                    // Use 3.5s default cue span, clamped by next cue below
                    cues += SubtitleCue(startMs, startMs + 3500L, cleaned)
                }
                if (!extractor.advance()) break
            }
        } catch (_: Exception) {
        } finally {
            runCatching { extractor.release() }
        }
        // Prevent overlapping cues
        val sorted = cues.sortedBy { it.startMs }
        return sorted.mapIndexed { idx, cue ->
            val nextStart = sorted.getOrNull(idx + 1)?.startMs
            val clampedEnd = if (nextStart != null && nextStart < cue.endMs) {
                (nextStart - 10L).coerceAtLeast(cue.startMs + 200L)
            } else cue.endMs
            cue.copy(endMs = clampedEnd)
        }
    }

    fun extractEmbeddedSubtitleWebVtt(
        context: Context,
        mediaUri: Uri,
        extractorTrackIndex: Int,
        format: String
    ): String {
        val cues = extractEmbeddedSubtitleCues(context, mediaUri, extractorTrackIndex, format)
        val sb = StringBuilder("WEBVTT\n\n")
        for (cue in cues) {
            sb.append(SubtitleConverter.formatVttTime(cue.startMs))
                .append(" --> ")
                .append(SubtitleConverter.formatVttTime(cue.endMs))
                .append('\n')
                .append(cue.text)
                .append("\n\n")
        }
        return sb.toString()
    }

    private fun cleanEmbeddedLine(raw: String, format: String): String {
        var s = raw.replace("\r\n", "\n").trim()
        if (format == "ass" || format == "ssa") {
            // MKV S_TEXT/ASS packets often start with ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text
            val parts = s.split(',', limit = 9)
            if (parts.size == 9) s = parts[8]
            s = s.replace(Regex("""\{[^}]*}"""), "")
                .replace("\\N", "\n")
                .replace("\\n", "\n")
        }
        s = s.replace(Regex("""<[^>]+>"""), "").trim()
        return s
    }
}
