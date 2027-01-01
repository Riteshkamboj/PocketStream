package com.pocketstream.app.scanner

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

/**
 * Parses .srt, .vtt, .ass, and .ssa subtitle files locally without external services,
 * producing both WebVTT (for browser <track>) and timed SubtitleCues (for Android player).
 */
object SubtitleConverter {

    private val srtTimeRegex = Regex("""(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})""")
    private val vttShortTimeRegex = Regex("""(\d{2}):(\d{2})\.(\d{3})\s*-->\s*(\d{2}):(\d{2})\.(\d{3})""")
    private val assTimeRegex = Regex("""(\d+):(\d{2}):(\d{2})\.(\d{2})""")
    private val htmlTagRegex = Regex("""<[^>]+>""")
    private val assOverrideRegex = Regex("""\{[^}]*}""")

    fun parseCues(rawContent: String, format: String): List<SubtitleCue> {
        val normalized = rawContent.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n')
        return when (format.lowercase()) {
            "ass", "ssa" -> parseAss(normalized)
            "vtt" -> parseSrtOrVtt(normalized)
            else -> parseSrtOrVtt(normalized)
        }
    }

    fun toWebVtt(rawContent: String, format: String): String {
        val cues = parseCues(rawContent, format)
        val sb = StringBuilder("WEBVTT\n\n")
        for (cue in cues) {
            sb.append(formatVttTime(cue.startMs))
                .append(" --> ")
                .append(formatVttTime(cue.endMs))
                .append('\n')
                .append(cue.text)
                .append("\n\n")
        }
        return sb.toString()
    }

    private fun parseSrtOrVtt(content: String): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        val blocks = content.split(Regex("""\n{2,}"""))
        for (block in blocks) {
            val lines = block.lines().map { it.trimEnd() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            if (lines[0].startsWith("WEBVTT", ignoreCase = true) ||
                lines[0].startsWith("NOTE", ignoreCase = true)
            ) continue

            var timeLineIdx = -1
            var startMs = -1L
            var endMs = -1L

            for (i in lines.indices) {
                val m = srtTimeRegex.find(lines[i])
                if (m != null) {
                    timeLineIdx = i
                    startMs = toMillis(
                        m.groupValues[1].toLong(),
                        m.groupValues[2].toLong(),
                        m.groupValues[3].toLong(),
                        padMillis(m.groupValues[4])
                    )
                    endMs = toMillis(
                        m.groupValues[5].toLong(),
                        m.groupValues[6].toLong(),
                        m.groupValues[7].toLong(),
                        padMillis(m.groupValues[8])
                    )
                    break
                }
                val shortM = vttShortTimeRegex.find(lines[i])
                if (shortM != null) {
                    timeLineIdx = i
                    startMs = toMillis(0, shortM.groupValues[1].toLong(), shortM.groupValues[2].toLong(), shortM.groupValues[3].toLong())
                    endMs = toMillis(0, shortM.groupValues[4].toLong(), shortM.groupValues[5].toLong(), shortM.groupValues[6].toLong())
                    break
                }
            }

            if (timeLineIdx >= 0 && startMs >= 0 && endMs > startMs) {
                val textLines = lines.drop(timeLineIdx + 1)
                    .joinToString("\n")
                    .let { htmlTagRegex.replace(it, "") }
                    .trim()
                if (textLines.isNotEmpty()) {
                    cues += SubtitleCue(startMs, endMs, textLines)
                }
            }
        }
        return cues.sortedBy { it.startMs }
    }

    private fun parseAss(content: String): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        var inEvents = false
        var formatOrder: List<String> = listOf("Layer", "Start", "End", "Style", "Name", "MarginL", "MarginR", "MarginV", "Effect", "Text")

        for (rawLine in content.lines()) {
            val line = rawLine.trim()
            if (line.equals("[Events]", ignoreCase = true)) {
                inEvents = true
                continue
            }
            if (line.startsWith("[") && !line.equals("[Events]", ignoreCase = true)) {
                inEvents = false
                continue
            }
            if (!inEvents) continue

            if (line.startsWith("Format:", ignoreCase = true)) {
                formatOrder = line.substringAfter(':').split(',').map { it.trim() }
            } else if (line.startsWith("Dialogue:", ignoreCase = true)) {
                val body = line.substringAfter(':').trimStart()
                val parts = body.split(',', limit = formatOrder.size)
                if (parts.size < formatOrder.size) continue

                val startIdx = formatOrder.indexOfFirst { it.equals("Start", ignoreCase = true) }
                val endIdx = formatOrder.indexOfFirst { it.equals("End", ignoreCase = true) }
                val textIdx = formatOrder.indexOfFirst { it.equals("Text", ignoreCase = true) }
                if (startIdx < 0 || endIdx < 0 || textIdx < 0) continue

                val startMs = parseAssTime(parts[startIdx].trim()) ?: continue
                val endMs = parseAssTime(parts[endIdx].trim()) ?: continue
                if (endMs <= startMs) continue

                val cleanedText = parts[textIdx]
                    .let { assOverrideRegex.replace(it, "") }
                    .replace("\\N", "\n")
                    .replace("\\n", "\n")
                    .replace("\\h", " ")
                    .trim()
                if (cleanedText.isNotEmpty()) {
                    cues += SubtitleCue(startMs, endMs, cleanedText)
                }
            }
        }
        return cues.sortedBy { it.startMs }
    }

    private fun parseAssTime(raw: String): Long? {
        val m = assTimeRegex.find(raw) ?: return null
        val h = m.groupValues[1].toLong()
        val min = m.groupValues[2].toLong()
        val s = m.groupValues[3].toLong()
        val cs = m.groupValues[4].toLong()
        return toMillis(h, min, s, cs * 10L)
    }

    private fun padMillis(raw: String): Long {
        return when (raw.length) {
            1 -> raw.toLong() * 100
            2 -> raw.toLong() * 10
            else -> raw.take(3).toLong()
        }
    }

    private fun toMillis(h: Long, m: Long, s: Long, ms: Long): Long =
        ((h * 3600L) + (m * 60L) + s) * 1000L + ms

    fun formatVttTime(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val mins = (safe % 3_600_000L) / 60_000L
        val secs = (safe % 60_000L) / 1_000L
        val millis = safe % 1_000L
        return "%02d:%02d:%02d.%03d".format(hours, mins, secs, millis)
    }
}
