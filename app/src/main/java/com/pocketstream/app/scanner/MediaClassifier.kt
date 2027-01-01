package com.pocketstream.app.scanner

import com.pocketstream.app.model.MediaType

data class ClassifiedMedia(
    val title: String,
    val mediaType: MediaType,
    val seriesName: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val episodeTitle: String? = null,
    val releaseYear: Int? = null,
    val genre: String? = null
)

/**
 * Pure-Kotlin offline media classifier using filename patterns and local folder hierarchy.
 */
object MediaClassifier {

    private val sxePattern = Regex(
        """(?i)(?:^|[\s._\-\[\(])S(\d{1,2})[\s._-]*E(\d{1,3})(?:[\s._\-\]\)]|$)"""
    )
    private val altXPattern = Regex(
        """(?i)(?:^|[\s._\-])(\d{1,2})x(\d{1,3})(?:[\s._\-]|$)"""
    )
    private val epOnlyPattern = Regex(
        """(?i)(?:^|[\s._\-])(?:Ep(?:isode)?[\s._-]*|E)(\d{1,3})(?:[\s._\-]|$)"""
    )
    private val seasonFolderPattern = Regex(
        """(?i)^(?:Season|Series|S)[\s._-]*(\d{1,2})$"""
    )
    private val yearPattern = Regex(
        """(?:\(|\[|[\s._-])((?:19|20)\d{2})(?:\)|\]|[\s._-]|$)"""
    )
    private val releaseTagsPattern = Regex(
        """(?i)\b(2160p|1080p|720p|480p|4k|uhd|hdr10?|dv|bluray|bdrip|brrip|webrip|web-dl|webdl|hdtv|dvdrip|x264|x265|h264|h265|hevc|av1|aac|ac3|eac3|dts|atmos|10bit|remux|yify|rarbg|proper|repack|extended|unrated|directors?[\s.]cut)\b.*"""
    )

    private val knownGenres = setOf(
        "action", "adventure", "animation", "anime", "biography", "comedy", "crime",
        "documentary", "drama", "family", "fantasy", "horror", "mystery", "romance",
        "sci-fi", "scifi", "science fiction", "thriller", "war", "western", "musical"
    )

    private val genericRootFolders = setOf(
        "movies", "movie", "films", "film", "videos", "video",
        "tv shows", "tv", "shows", "series", "tv series", "media", "downloads"
    )

    fun classify(fileName: String, relativePath: String): ClassifiedMedia {
        val baseName = fileName.substringBeforeLast('.')
        val pathSegments = relativePath.split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        // Segments excluding the filename itself
        val parentFolders = if (pathSegments.size > 1) pathSegments.dropLast(1) else emptyList()

        // 1. Check SxxExx or 1x02 pattern in filename
        val sxeMatch = sxePattern.find(baseName) ?: altXPattern.find(baseName)
        if (sxeMatch != null) {
            val seasonNum = sxeMatch.groupValues[1].toIntOrNull() ?: 1
            val episodeNum = sxeMatch.groupValues[2].toIntOrNull() ?: 1
            val before = baseName.substring(0, sxeMatch.range.first)
            val after = baseName.substring((sxeMatch.range.last + 1).coerceAtMost(baseName.length))

            val seriesFromFile = cleanTitle(before)
            val seriesFromFolder = inferSeriesNameFromFolders(parentFolders)
            val seriesName = seriesFromFile.ifBlank { seriesFromFolder }.ifBlank { "Unknown Series" }
            val epTitle = cleanEpisodeTitle(after)
            val year = extractYear(baseName)
            val genre = inferGenreFromFolders(parentFolders)

            val displayTitle = if (!epTitle.isNullOrBlank()) {
                "$seriesName - S%02dE%02d - $epTitle".format(seasonNum, episodeNum)
            } else {
                "$seriesName - S%02dE%02d".format(seasonNum, episodeNum)
            }

            return ClassifiedMedia(
                title = displayTitle,
                mediaType = MediaType.EPISODE,
                seriesName = seriesName,
                seasonNumber = seasonNum,
                episodeNumber = episodeNum,
                episodeTitle = epTitle,
                releaseYear = year,
                genre = genre
            )
        }

        // 2. Check Season folder + Episode number (e.g. Dark/Season 01/Episode 03.mp4 or 03.mp4)
        val seasonFolderIdx = parentFolders.indexOfLast { seasonFolderPattern.matches(it) }
        if (seasonFolderIdx >= 0) {
            val seasonNum = seasonFolderPattern.find(parentFolders[seasonFolderIdx])!!
                .groupValues[1].toIntOrNull() ?: 1
            val seriesName = parentFolders.getOrNull(seasonFolderIdx - 1)
                ?.takeIf { it.lowercase() !in genericRootFolders }
                ?.let { cleanTitle(it) }
                ?: "Unknown Series"
            val epMatch = epOnlyPattern.find(baseName)
            val epNum = epMatch?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""^(\d{1,3})\b""").find(baseName)?.groupValues?.get(1)?.toIntOrNull()
                ?: 1
            val epTitle = cleanEpisodeTitle(
                if (epMatch != null) baseName.substring((epMatch.range.last + 1).coerceAtMost(baseName.length)) else ""
            )
            val displayTitle = if (!epTitle.isNullOrBlank()) {
                "$seriesName - S%02dE%02d - $epTitle".format(seasonNum, epNum)
            } else {
                "$seriesName - S%02dE%02d".format(seasonNum, epNum)
            }
            return ClassifiedMedia(
                title = displayTitle,
                mediaType = MediaType.EPISODE,
                seriesName = seriesName,
                seasonNumber = seasonNum,
                episodeNumber = epNum,
                episodeTitle = epTitle,
                releaseYear = extractYear(baseName),
                genre = inferGenreFromFolders(parentFolders)
            )
        }

        // 3. Check if under a TV/Series root folder even without explicit SxxExx
        val underTvRoot = parentFolders.any {
            val low = it.lowercase()
            low in setOf("tv shows", "tv", "tv series", "series", "shows")
        }
        if (underTvRoot && parentFolders.size >= 2) {
            val epMatch = epOnlyPattern.find(baseName)
            if (epMatch != null) {
                val epNum = epMatch.groupValues[1].toIntOrNull() ?: 1
                val seriesName = inferSeriesNameFromFolders(parentFolders).ifBlank { "Unknown Series" }
                return ClassifiedMedia(
                    title = "$seriesName - S01E%02d".format(epNum),
                    mediaType = MediaType.EPISODE,
                    seriesName = seriesName,
                    seasonNumber = 1,
                    episodeNumber = epNum,
                    releaseYear = extractYear(baseName),
                    genre = inferGenreFromFolders(parentFolders)
                )
            }
        }

        // 4. Otherwise classify as Movie (or Unknown if completely unparseable empty title)
        val year = extractYear(baseName)
        val cleaned = cleanTitle(baseName)
        val genre = inferGenreFromFolders(parentFolders)
        return if (cleaned.isBlank()) {
            ClassifiedMedia(
                title = baseName.ifBlank { fileName },
                mediaType = MediaType.UNKNOWN,
                releaseYear = year,
                genre = genre
            )
        } else {
            ClassifiedMedia(
                title = cleaned,
                mediaType = MediaType.MOVIE,
                releaseYear = year,
                genre = genre
            )
        }
    }

    private fun inferSeriesNameFromFolders(parentFolders: List<String>): String {
        for (folder in parentFolders.reversed()) {
            if (seasonFolderPattern.matches(folder)) continue
            if (folder.lowercase() in genericRootFolders) continue
            if (folder.lowercase() in knownGenres) continue
            return cleanTitle(folder)
        }
        return ""
    }

    private fun inferGenreFromFolders(parentFolders: List<String>): String? {
        for (folder in parentFolders) {
            val norm = folder.trim().lowercase()
            if (norm in knownGenres) {
                return folder.trim().replaceFirstChar { it.uppercaseChar() }
            }
        }
        return null
    }

    private fun extractYear(raw: String): Int? {
        val matches = yearPattern.findAll(raw).toList()
        return matches.lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
    }

    fun cleanTitle(raw: String): String {
        var s = raw
            .replace('.', ' ')
            .replace('_', ' ')
        // Strip release tags and trailing metadata
        s = releaseTagsPattern.replace(s, "")
        // Strip bracketed tags like [1080p] or (2014)
        s = s.replace(Regex("""\[[^\]]*]"""), " ")
        s = s.replace(Regex("""\(\s*(?:19|20)\d{2}\s*\)"""), " ")
        s = s.replace(Regex("""\b(?:19|20)\d{2}\b$"""), " ")
        s = s.replace(Regex("""[\s\-]+$"""), "")
        s = s.replace(Regex("""\s{2,}"""), " ").trim()
        return s
    }

    private fun cleanEpisodeTitle(raw: String): String? {
        var s = raw.replace('.', ' ').replace('_', ' ').trim()
        s = s.replace(Regex("""^[\s\-:]+"""), "")
        s = releaseTagsPattern.replace(s, "")
        s = s.replace(Regex("""\[[^\]]*]"""), " ")
        s = s.replace(Regex("""\s{2,}"""), " ").trim()
        return s.takeIf { it.isNotBlank() && it.length > 1 }
    }
}
