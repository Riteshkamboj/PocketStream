package com.pocketstream.app.scanner

import com.pocketstream.app.model.MediaType
import org.junit.Assert.*
import org.junit.Test

class MediaClassifierTest {

    @Test
    fun classifiesMovieWithYearAndGenreFolder() {
        val res = MediaClassifier.classify(
            fileName = "Interstellar (2014).mkv",
            relativePath = "Movies/Sci-Fi/Interstellar (2014).mkv"
        )
        assertEquals(MediaType.MOVIE, res.mediaType)
        assertEquals("Interstellar", res.title)
        assertEquals(2014, res.releaseYear)
        assertEquals("Sci-Fi", res.genre)
    }

    @Test
    fun classifiesDotSeparatedSeriesEpisode() {
        val res = MediaClassifier.classify(
            fileName = "Breaking.Bad.S01E02.720p.mkv",
            relativePath = "TV Shows/Breaking Bad/Season 01/Breaking.Bad.S01E02.720p.mkv"
        )
        assertEquals(MediaType.EPISODE, res.mediaType)
        assertEquals("Breaking Bad", res.seriesName)
        assertEquals(1, res.seasonNumber)
        assertEquals(2, res.episodeNumber)
    }

    @Test
    fun classifiesEpisodeWithEpisodeTitle() {
        val res = MediaClassifier.classify(
            fileName = "Dark - S02E03 - Ghosts.mp4",
            relativePath = "TV Shows/Dark/Season 02/Dark - S02E03 - Ghosts.mp4"
        )
        assertEquals(MediaType.EPISODE, res.mediaType)
        assertEquals("Dark", res.seriesName)
        assertEquals(2, res.seasonNumber)
        assertEquals(3, res.episodeNumber)
        assertEquals("Ghosts", res.episodeTitle)
    }

    @Test
    fun infersSeriesNameFromFolderWhenFilenameIsS01E01Only() {
        val res = MediaClassifier.classify(
            fileName = "S01E01.mkv",
            relativePath = "TV Shows/Dark/Season 01/S01E01.mkv"
        )
        assertEquals(MediaType.EPISODE, res.mediaType)
        assertEquals("Dark", res.seriesName)
        assertEquals(1, res.seasonNumber)
        assertEquals(1, res.episodeNumber)
    }
}
