package com.pocketstream.app.server

data class ByteRange(
    val start: Long,
    val end: Long,
    val totalLength: Long
) {
    val contentLength: Long get() = end - start + 1
    fun toContentRangeHeader(): String = "bytes $start-$end/$totalLength"
}

object HttpRangeParser {
    sealed class ParseResult {
        data object NoRange : ParseResult()
        data class ValidRange(val range: ByteRange) : ParseResult()
        data object InvalidRange : ParseResult()
    }

    /**
     * Parses RFC 7233 single-range headers:
     * - bytes=0-
     * - bytes=100-500
     * - bytes=-500
     */
    fun parse(rangeHeader: String?, totalLength: Long): ParseResult {
        if (rangeHeader.isNullOrBlank()) return ParseResult.NoRange
        if (totalLength <= 0) return ParseResult.InvalidRange

        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) {
            return ParseResult.InvalidRange
        }

        val spec = trimmed.substring(6).trim()
        // Reject multi-range for predictable bounded streaming
        if (spec.contains(',')) {
            val first = spec.substringBefore(',').trim()
            return parseSingleSpec(first, totalLength)
        }
        return parseSingleSpec(spec, totalLength)
    }

    private fun parseSingleSpec(spec: String, totalLength: Long): ParseResult {
        val dashIdx = spec.indexOf('-')
        if (dashIdx < 0) return ParseResult.InvalidRange

        val startStr = spec.substring(0, dashIdx).trim()
        val endStr = spec.substring(dashIdx + 1).trim()

        return try {
            if (startStr.isEmpty()) {
                // Suffix byte range: bytes=-500
                val suffix = endStr.toLong()
                if (suffix <= 0) return ParseResult.InvalidRange
                val start = (totalLength - suffix).coerceAtLeast(0L)
                val end = totalLength - 1
                ParseResult.ValidRange(ByteRange(start, end, totalLength))
            } else {
                val start = startStr.toLong()
                if (start < 0 || start >= totalLength) return ParseResult.InvalidRange
                val end = if (endStr.isEmpty()) {
                    totalLength - 1
                } else {
                    endStr.toLong().coerceAtMost(totalLength - 1)
                }
                if (end < start) return ParseResult.InvalidRange
                ParseResult.ValidRange(ByteRange(start, end, totalLength))
            }
        } catch (_: NumberFormatException) {
            ParseResult.InvalidRange
        }
    }
}
