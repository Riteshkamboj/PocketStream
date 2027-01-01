package com.pocketstream.app.data.db

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.pocketstream.app.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class MediaRepository(private val dbHelper: PocketStreamDbHelper) {
    private val lock = Any()

    private val _libraryVersion = MutableStateFlow(0L)
    val libraryVersion: StateFlow<Long> = _libraryVersion.asStateFlow()

    fun notifyChanged() {
        _libraryVersion.value = _libraryVersion.value + 1
    }

    // --- Folders ---

    fun getFolders(): List<MediaFolder> = synchronized(lock) {
        val result = mutableListOf<MediaFolder>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT id, tree_uri, display_name, added_at_ms, last_scanned_at_ms, accessible FROM media_folders ORDER BY added_at_ms ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                result += MediaFolder(
                    id = c.getLong(0),
                    treeUri = c.getString(1),
                    displayName = c.getString(2),
                    addedAtMs = c.getLong(3),
                    lastScannedAtMs = c.getLong(4),
                    accessible = c.getInt(5) == 1
                )
            }
        }
        result
    }

    fun upsertFolder(treeUri: String, displayName: String, accessible: Boolean = true): Long = synchronized(lock) {
        val db = dbHelper.writableDatabase
        val existingId = db.rawQuery(
            "SELECT id FROM media_folders WHERE tree_uri = ?",
            arrayOf(treeUri)
        ).use { if (it.moveToFirst()) it.getLong(0) else null }

        val cv = ContentValues().apply {
            put("tree_uri", treeUri)
            put("display_name", displayName)
            put("accessible", if (accessible) 1 else 0)
        }
        val id = if (existingId == null) {
            cv.put("added_at_ms", System.currentTimeMillis())
            db.insert("media_folders", null, cv)
        } else {
            db.update("media_folders", cv, "id = ?", arrayOf(existingId.toString()))
            existingId
        }
        notifyChanged()
        id
    }

    fun updateFolderScanState(treeUri: String, accessible: Boolean, scannedAtMs: Long) = synchronized(lock) {
        val cv = ContentValues().apply {
            put("accessible", if (accessible) 1 else 0)
            put("last_scanned_at_ms", scannedAtMs)
        }
        dbHelper.writableDatabase.update("media_folders", cv, "tree_uri = ?", arrayOf(treeUri))
        notifyChanged()
    }

    fun removeFolder(treeUri: String) = synchronized(lock) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.delete("media_items", "folder_uri = ?", arrayOf(treeUri))
            db.delete("media_folders", "tree_uri = ?", arrayOf(treeUri))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        notifyChanged()
    }

    // --- Media Items ---

    fun getAllMedia(): List<MediaItem> = synchronized(lock) {
        val list = mutableListOf<MediaItem>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM media_items ORDER BY title COLLATE NOCASE ASC",
            null
        ).use { c ->
            while (c.moveToNext()) list += cursorToMediaItem(c)
        }
        list
    }

    fun getMediaById(id: Long): MediaItem? = synchronized(lock) {
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM media_items WHERE id = ?",
            arrayOf(id.toString())
        ).use { c ->
            if (c.moveToFirst()) cursorToMediaItem(c) else null
        }
    }

    fun getMediaByUri(uri: String): MediaItem? = synchronized(lock) {
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM media_items WHERE uri = ?",
            arrayOf(uri)
        ).use { c ->
            if (c.moveToFirst()) cursorToMediaItem(c) else null
        }
    }

    fun getMovies(includeDuplicates: Boolean = false): List<MediaItem> = synchronized(lock) {
        val dupClause = if (includeDuplicates) "" else "AND is_duplicate = 0"
        val list = mutableListOf<MediaItem>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM media_items WHERE media_type = ? $dupClause ORDER BY title COLLATE NOCASE ASC",
            arrayOf(MediaType.MOVIE.dbValue)
        ).use { c ->
            while (c.moveToNext()) list += cursorToMediaItem(c)
        }
        list
    }

    fun getEpisodes(): List<MediaItem> = synchronized(lock) {
        val list = mutableListOf<MediaItem>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM media_items WHERE media_type = ? AND is_duplicate = 0 ORDER BY series_name COLLATE NOCASE ASC, season_number ASC, episode_number ASC, title COLLATE NOCASE ASC",
            arrayOf(MediaType.EPISODE.dbValue)
        ).use { c ->
            while (c.moveToNext()) list += cursorToMediaItem(c)
        }
        list
    }

    fun getUnknownVideos(): List<MediaItem> = synchronized(lock) {
        val list = mutableListOf<MediaItem>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM media_items WHERE media_type = ? AND is_duplicate = 0 ORDER BY title COLLATE NOCASE ASC",
            arrayOf(MediaType.UNKNOWN.dbValue)
        ).use { c ->
            while (c.moveToNext()) list += cursorToMediaItem(c)
        }
        list
    }

    fun getTvSeriesGroups(): List<TvSeriesGroup> {
        val episodes = getEpisodes()
        return episodes.groupBy { it.seriesName?.ifBlank { null } ?: "Unknown Series" }
            .entries
            .sortedBy { it.key.lowercase() }
            .map { (seriesName, eps) ->
                val seasons = eps.groupBy { it.seasonNumber ?: 1 }
                    .toSortedMap()
                    .mapValues { (_, sEps) ->
                        sEps.sortedWith(compareBy({ it.episodeNumber ?: Int.MAX_VALUE }, { it.fileName }))
                    }
                val firstEp = eps.first()
                TvSeriesGroup(
                    seriesName = seriesName,
                    representativeMediaId = firstEp.id,
                    seasons = seasons,
                    totalEpisodes = eps.size,
                    genre = eps.firstNotNullOfOrNull { it.genre },
                    releaseYear = eps.firstNotNullOfOrNull { it.releaseYear }
                )
            }
    }

    fun getRecentlyAdded(limit: Int = 20): List<MediaItem> = synchronized(lock) {
        val list = mutableListOf<MediaItem>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM media_items WHERE is_duplicate = 0 ORDER BY added_at_ms DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) list += cursorToMediaItem(c)
        }
        list
    }

    fun getFavorites(): List<MediaItem> = synchronized(lock) {
        val list = mutableListOf<MediaItem>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM media_items WHERE is_favorite = 1 AND is_duplicate = 0 ORDER BY title COLLATE NOCASE ASC",
            null
        ).use { c ->
            while (c.moveToNext()) list += cursorToMediaItem(c)
        }
        list
    }

    fun searchMedia(query: String): List<MediaItem> = synchronized(lock) {
        val pattern = "%${query.trim()}%"
        val list = mutableListOf<MediaItem>()
        dbHelper.readableDatabase.rawQuery(
            """
            SELECT * FROM media_items
            WHERE is_duplicate = 0 AND (
                title LIKE ? COLLATE NOCASE OR
                series_name LIKE ? COLLATE NOCASE OR
                genre LIKE ? COLLATE NOCASE OR
                file_name LIKE ? COLLATE NOCASE
            )
            ORDER BY title COLLATE NOCASE ASC
            LIMIT 100
            """.trimIndent(),
            arrayOf(pattern, pattern, pattern, pattern)
        ).use { c ->
            while (c.moveToNext()) list += cursorToMediaItem(c)
        }
        list
    }

    fun upsertMediaItem(item: MediaItem): Long = synchronized(lock) {
        val db = dbHelper.writableDatabase
        val existing = getMediaByUri(item.uri)
        val cv = ContentValues().apply {
            put("uri", item.uri)
            put("folder_uri", item.folderUri)
            put("relative_path", item.relativePath)
            put("file_name", item.fileName)
            put("mime_type", item.mimeType)
            put("size_bytes", item.sizeBytes)
            put("last_modified_ms", item.lastModifiedMs)
            put("duration_ms", item.durationMs)
            put("width", item.width)
            put("height", item.height)
            put("video_codec", item.videoCodec)
            put("audio_codec", item.audioCodec)
            put("is_supported", if (item.isSupportedByDevice) 1 else 0)
            put("support_warning", item.supportWarning)
            put("is_duplicate", if (item.isDuplicate) 1 else 0)
            if (item.duplicateOfId != null) put("duplicate_of_id", item.duplicateOfId) else putNull("duplicate_of_id")

            // Preserve manual classification overrides on incremental rescans
            if (existing == null || !existing.manualOverride) {
                put("title", item.title)
                put("media_type", item.mediaType.dbValue)
                put("series_name", item.seriesName)
                if (item.seasonNumber != null) put("season_number", item.seasonNumber) else putNull("season_number")
                if (item.episodeNumber != null) put("episode_number", item.episodeNumber) else putNull("episode_number")
                put("episode_title", item.episodeTitle)
                if (item.releaseYear != null) put("release_year", item.releaseYear) else putNull("release_year")
                put("genre", item.genre)
            }
        }
        return if (existing == null) {
            cv.put("is_favorite", if (item.isFavorite) 1 else 0)
            cv.put("manual_override", if (item.manualOverride) 1 else 0)
            cv.put("added_at_ms", item.addedAtMs)
            db.insert("media_items", null, cv)
        } else {
            db.update("media_items", cv, "id = ?", arrayOf(existing.id.toString()))
            existing.id
        }
    }

    fun updateManualClassification(
        mediaId: Long,
        title: String,
        mediaType: MediaType,
        seriesName: String?,
        seasonNumber: Int?,
        episodeNumber: Int?,
        releaseYear: Int?,
        genre: String?
    ) = synchronized(lock) {
        val cv = ContentValues().apply {
            put("title", title.trim())
            put("media_type", mediaType.dbValue)
            put("series_name", seriesName?.trim()?.ifBlank { null })
            if (seasonNumber != null) put("season_number", seasonNumber) else putNull("season_number")
            if (episodeNumber != null) put("episode_number", episodeNumber) else putNull("episode_number")
            if (releaseYear != null) put("release_year", releaseYear) else putNull("release_year")
            put("genre", genre?.trim()?.ifBlank { null })
            put("manual_override", 1)
        }
        dbHelper.writableDatabase.update("media_items", cv, "id = ?", arrayOf(mediaId.toString()))
        notifyChanged()
    }

    fun setFavorite(mediaId: Long, favorite: Boolean) = synchronized(lock) {
        val cv = ContentValues().apply { put("is_favorite", if (favorite) 1 else 0) }
        dbHelper.writableDatabase.update("media_items", cv, "id = ?", arrayOf(mediaId.toString()))
        notifyChanged()
    }

    fun deleteMediaNotInFolderUris(folderUri: String, activeUris: Set<String>) = synchronized(lock) {
        val db = dbHelper.writableDatabase
        val toDelete = mutableListOf<Long>()
        db.rawQuery(
            "SELECT id, uri FROM media_items WHERE folder_uri = ?",
            arrayOf(folderUri)
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val uri = c.getString(1)
                if (!activeUris.contains(uri)) {
                    toDelete += id
                }
            }
        }
        if (toDelete.isNotEmpty()) {
            db.beginTransaction()
            try {
                for (id in toDelete) {
                    db.delete("media_items", "id = ?", arrayOf(id.toString()))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun getMediaMapForFolder(folderUri: String): Map<String, Pair<Long, Long>> = synchronized(lock) {
        val map = HashMap<String, Pair<Long, Long>>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT uri, size_bytes, last_modified_ms FROM media_items WHERE folder_uri = ?",
            arrayOf(folderUri)
        ).use { c ->
            while (c.moveToNext()) {
                map[c.getString(0)] = c.getLong(1) to c.getLong(2)
            }
        }
        map
    }

    // --- Subtitles ---

    fun replaceSubtitlesForMedia(mediaId: Long, tracks: List<SubtitleTrack>) = synchronized(lock) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.delete("subtitle_tracks", "media_id = ?", arrayOf(mediaId.toString()))
            for (t in tracks) {
                val cv = ContentValues().apply {
                    put("media_id", mediaId)
                    put("uri", t.uri)
                    put("display_name", t.displayName)
                    put("language", t.language)
                    put("format", t.format)
                }
                db.insertWithOnConflict("subtitle_tracks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getSubtitlesForMedia(mediaId: Long): List<SubtitleTrack> = synchronized(lock) {
        val list = mutableListOf<SubtitleTrack>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT id, media_id, uri, display_name, language, format FROM subtitle_tracks WHERE media_id = ? ORDER BY id ASC",
            arrayOf(mediaId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list += SubtitleTrack(
                    id = c.getLong(0),
                    mediaId = c.getLong(1),
                    uri = c.getString(2),
                    displayName = c.getString(3),
                    language = c.getString(4),
                    format = c.getString(5)
                )
            }
        }
        list
    }

    // --- Playback History ---

    fun savePlaybackProgress(
        mediaId: Long,
        deviceId: String,
        positionMs: Long,
        durationMs: Long
    ) = synchronized(lock) {
        val effectiveDuration = durationMs.coerceAtLeast(0L)
        val watched = effectiveDuration > 0 && positionMs >= (effectiveDuration * 0.92).toLong()
        val cv = ContentValues().apply {
            put("media_id", mediaId)
            put("device_id", deviceId)
            put("position_ms", positionMs.coerceAtLeast(0L))
            put("duration_ms", effectiveDuration)
            put("watched", if (watched) 1 else 0)
            put("last_played_at_ms", System.currentTimeMillis())
        }
        dbHelper.writableDatabase.insertWithOnConflict("playback_history", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        notifyChanged()
    }

    fun getPlaybackHistory(mediaId: Long, deviceId: String? = null): PlaybackHistoryEntry? = synchronized(lock) {
        val sql = if (deviceId != null) {
            "SELECT media_id, device_id, position_ms, duration_ms, watched, last_played_at_ms FROM playback_history WHERE media_id = ? AND device_id = ?"
        } else {
            "SELECT media_id, device_id, position_ms, duration_ms, watched, last_played_at_ms FROM playback_history WHERE media_id = ? ORDER BY last_played_at_ms DESC LIMIT 1"
        }
        val args = if (deviceId != null) arrayOf(mediaId.toString(), deviceId) else arrayOf(mediaId.toString())
        dbHelper.readableDatabase.rawQuery(sql, args).use { c ->
            if (c.moveToFirst()) {
                PlaybackHistoryEntry(
                    mediaId = c.getLong(0),
                    deviceId = c.getString(1),
                    positionMs = c.getLong(2),
                    durationMs = c.getLong(3),
                    watched = c.getInt(4) == 1,
                    lastPlayedAtMs = c.getLong(5)
                )
            } else null
        }
    }

    fun getContinueWatching(deviceId: String? = null, limit: Int = 20): List<ContinueWatchingItem> = synchronized(lock) {
        val list = mutableListOf<ContinueWatchingItem>()
        val sql = if (deviceId != null) {
            """
            SELECT m.*, h.device_id, h.position_ms, h.duration_ms, h.watched, h.last_played_at_ms
            FROM playback_history h
            JOIN media_items m ON m.id = h.media_id
            WHERE h.device_id = ? AND h.watched = 0 AND h.position_ms > 5000 AND m.is_duplicate = 0
            ORDER BY h.last_played_at_ms DESC
            LIMIT ?
            """.trimIndent()
        } else {
            """
            SELECT m.*, h.device_id, h.position_ms, h.duration_ms, h.watched, MAX(h.last_played_at_ms) as latest
            FROM playback_history h
            JOIN media_items m ON m.id = h.media_id
            WHERE h.watched = 0 AND h.position_ms > 5000 AND m.is_duplicate = 0
            GROUP BY m.id
            ORDER BY latest DESC
            LIMIT ?
            """.trimIndent()
        }
        val args = if (deviceId != null) arrayOf(deviceId, limit.toString()) else arrayOf(limit.toString())
        dbHelper.readableDatabase.rawQuery(sql, args).use { c ->
            val colCount = c.columnCount
            while (c.moveToNext()) {
                val media = cursorToMediaItem(c)
                val history = PlaybackHistoryEntry(
                    mediaId = media.id,
                    deviceId = c.getString(colCount - 5),
                    positionMs = c.getLong(colCount - 4),
                    durationMs = c.getLong(colCount - 3),
                    watched = c.getInt(colCount - 2) == 1,
                    lastPlayedAtMs = c.getLong(colCount - 1)
                )
                list += ContinueWatchingItem(media, history)
            }
        }
        list
    }

    // --- Settings ---

    fun getSettings(): AppSettings = synchronized(lock) {
        val map = mutableMapOf<String, String>()
        dbHelper.readableDatabase.rawQuery("SELECT key, value FROM app_settings", null).use { c ->
            while (c.moveToNext()) map[c.getString(0)] = c.getString(1)
        }
        AppSettings(
            serverPort = map["server_port"]?.toIntOrNull() ?: 8080,
            requirePin = map["require_pin"]?.toBooleanStrictOrNull() ?: true,
            accessPin = map["access_pin"] ?: "",
            maxSimultaneousStreams = map["max_streams"]?.toIntOrNull() ?: 4,
            thumbnailCacheMaxMb = map["thumb_cache_mb"]?.toIntOrNull() ?: 64,
            defaultQuality = map["default_quality"] ?: "Direct Play",
            defaultAudioOutput = AudioOutputTarget.fromWire(map["default_audio_output"]),
            darkTheme = map["dark_theme"]?.toBooleanStrictOrNull() ?: true
        )
    }

    fun saveSettings(settings: AppSettings) = synchronized(lock) {
        val db = dbHelper.writableDatabase
        val pairs = mapOf(
            "server_port" to settings.serverPort.toString(),
            "require_pin" to settings.requirePin.toString(),
            "access_pin" to settings.accessPin,
            "max_streams" to settings.maxSimultaneousStreams.toString(),
            "thumb_cache_mb" to settings.thumbnailCacheMaxMb.toString(),
            "default_quality" to settings.defaultQuality,
            "default_audio_output" to settings.defaultAudioOutput.wireValue,
            "dark_theme" to settings.darkTheme.toString()
        )
        db.beginTransaction()
        try {
            for ((k, v) in pairs) {
                val cv = ContentValues().apply {
                    put("key", k)
                    put("value", v)
                }
                db.insertWithOnConflict("app_settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        notifyChanged()
    }

    fun getLibraryStats(): Triple<Int, Int, Long> = synchronized(lock) {
        var count = 0
        var totalBytes = 0L
        dbHelper.readableDatabase.rawQuery(
            "SELECT COUNT(*), COALESCE(SUM(size_bytes), 0) FROM media_items WHERE is_duplicate = 0",
            null
        ).use { c ->
            if (c.moveToFirst()) {
                count = c.getInt(0)
                totalBytes = c.getLong(1)
            }
        }
        var dupCount = 0
        dbHelper.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM media_items WHERE is_duplicate = 1",
            null
        ).use { c ->
            if (c.moveToFirst()) dupCount = c.getInt(0)
        }
        Triple(count, dupCount, totalBytes)
    }

    private fun cursorToMediaItem(c: Cursor): MediaItem {
        fun nullableInt(col: String): Int? {
            val idx = c.getColumnIndexOrThrow(col)
            return if (c.isNull(idx)) null else c.getInt(idx)
        }
        fun nullableLong(col: String): Long? {
            val idx = c.getColumnIndexOrThrow(col)
            return if (c.isNull(idx)) null else c.getLong(idx)
        }
        fun nullableString(col: String): String? {
            val idx = c.getColumnIndexOrThrow(col)
            return if (c.isNull(idx)) null else c.getString(idx)
        }
        return MediaItem(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            uri = c.getString(c.getColumnIndexOrThrow("uri")),
            folderUri = c.getString(c.getColumnIndexOrThrow("folder_uri")),
            relativePath = c.getString(c.getColumnIndexOrThrow("relative_path")),
            fileName = c.getString(c.getColumnIndexOrThrow("file_name")),
            title = c.getString(c.getColumnIndexOrThrow("title")),
            mediaType = MediaType.fromDb(c.getString(c.getColumnIndexOrThrow("media_type"))),
            seriesName = nullableString("series_name"),
            seasonNumber = nullableInt("season_number"),
            episodeNumber = nullableInt("episode_number"),
            episodeTitle = nullableString("episode_title"),
            releaseYear = nullableInt("release_year"),
            genre = nullableString("genre"),
            mimeType = c.getString(c.getColumnIndexOrThrow("mime_type")),
            sizeBytes = c.getLong(c.getColumnIndexOrThrow("size_bytes")),
            lastModifiedMs = c.getLong(c.getColumnIndexOrThrow("last_modified_ms")),
            durationMs = c.getLong(c.getColumnIndexOrThrow("duration_ms")),
            width = c.getInt(c.getColumnIndexOrThrow("width")),
            height = c.getInt(c.getColumnIndexOrThrow("height")),
            videoCodec = nullableString("video_codec"),
            audioCodec = nullableString("audio_codec"),
            isSupportedByDevice = c.getInt(c.getColumnIndexOrThrow("is_supported")) == 1,
            supportWarning = nullableString("support_warning"),
            isDuplicate = c.getInt(c.getColumnIndexOrThrow("is_duplicate")) == 1,
            duplicateOfId = nullableLong("duplicate_of_id"),
            isFavorite = c.getInt(c.getColumnIndexOrThrow("is_favorite")) == 1,
            manualOverride = c.getInt(c.getColumnIndexOrThrow("manual_override")) == 1,
            addedAtMs = c.getLong(c.getColumnIndexOrThrow("added_at_ms"))
        )
    }
}
