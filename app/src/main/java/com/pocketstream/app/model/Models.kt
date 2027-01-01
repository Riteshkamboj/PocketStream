package com.pocketstream.app.model

enum class MediaType(val dbValue: String) {
    MOVIE("movie"),
    EPISODE("episode"),
    UNKNOWN("unknown");

    companion object {
        fun fromDb(value: String?): MediaType =
            entries.firstOrNull { it.dbValue == value } ?: UNKNOWN
    }
}

enum class OutputMode(val wireValue: String, val label: String) {
    VIDEO_AUDIO("VIDEO_AUDIO", "Video + Audio"),
    VIDEO_ONLY("VIDEO_ONLY", "Video Only"),
    AUDIO_ONLY("AUDIO_ONLY", "Audio Only"),
    DISABLED("DISABLED", "Disabled");

    companion object {
        fun fromWire(value: String?): OutputMode =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: VIDEO_AUDIO
    }
}

enum class AudioOutputTarget(val wireValue: String, val label: String) {
    DEVICE("DEVICE", "Browser / Playing Device"),
    ANDROID_HOST("ANDROID_HOST", "Android Phone"),
    MUTED("MUTED", "Muted");

    companion object {
        fun fromWire(value: String?): AudioOutputTarget =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: DEVICE
    }
}

data class MediaFolder(
    val id: Long = 0,
    val treeUri: String,
    val displayName: String,
    val addedAtMs: Long,
    val lastScannedAtMs: Long = 0,
    val accessible: Boolean = true
)

data class SubtitleTrack(
    val id: Long = 0,
    val mediaId: Long,
    val uri: String,
    val displayName: String,
    val language: String,
    val format: String // srt, vtt, ass, ssa
)

data class MediaItem(
    val id: Long = 0,
    val uri: String,
    val folderUri: String,
    val relativePath: String,
    val fileName: String,
    val title: String,
    val mediaType: MediaType,
    val seriesName: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val episodeTitle: String? = null,
    val releaseYear: Int? = null,
    val genre: String? = null,
    val mimeType: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val durationMs: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val isSupportedByDevice: Boolean = true,
    val supportWarning: String? = null,
    val isDuplicate: Boolean = false,
    val duplicateOfId: Long? = null,
    val isFavorite: Boolean = false,
    val manualOverride: Boolean = false,
    val addedAtMs: Long = System.currentTimeMillis()
) {
    val resolutionLabel: String
        get() = when {
            height >= 2160 -> "4K"
            height >= 1440 -> "1440p"
            height >= 1080 -> "1080p"
            height >= 720 -> "720p"
            height >= 480 -> "480p"
            height > 0 -> "${height}p"
            else -> ""
        }

    val durationLabel: String
        get() {
            if (durationMs <= 0) return ""
            val totalSec = durationMs / 1000
            val hours = totalSec / 3600
            val mins = (totalSec % 3600) / 60
            return if (hours > 0) "${hours}h ${mins}m" else "${mins}m"
        }

    val episodeCode: String
        get() {
            val s = seasonNumber ?: return ""
            val e = episodeNumber ?: return "S%02d".format(s)
            return "S%02dE%02d".format(s, e)
        }
}

data class TvSeriesGroup(
    val seriesName: String,
    val representativeMediaId: Long,
    val seasons: Map<Int, List<MediaItem>>,
    val totalEpisodes: Int,
    val genre: String? = null,
    val releaseYear: Int? = null
)

data class PlaybackHistoryEntry(
    val mediaId: Long,
    val deviceId: String,
    val positionMs: Long,
    val durationMs: Long,
    val watched: Boolean,
    val lastPlayedAtMs: Long
) {
    val progressPercent: Int
        get() = if (durationMs > 0) ((positionMs * 100) / durationMs).toInt().coerceIn(0, 100) else 0
}

data class ContinueWatchingItem(
    val media: MediaItem,
    val history: PlaybackHistoryEntry
)

data class AudioTrackInfo(
    val index: Int,
    val extractorTrackIndex: Int,
    val language: String,
    val label: String,
    val codec: String,
    val channels: Int
)

data class DeviceSession(
    val sessionId: String,
    val deviceName: String,
    val deviceType: String, // "PC", "Android", "Tablet", "LocalPhone", "Browser"
    val clientIp: String,
    val mediaId: Long? = null,
    val mediaTitle: String? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val speed: Float = 1.0f,
    val isPlaying: Boolean = false,
    val volume: Float = 1.0f,
    val outputMode: OutputMode = OutputMode.VIDEO_AUDIO,
    val audioOutputTarget: AudioOutputTarget = AudioOutputTarget.DEVICE,
    val audioTrackIndex: Int = 0,
    val audioDelayMs: Long = 0L,
    val clockOffsetMs: Long = 0L,
    val subtitleIndex: Int = -1,
    val isFullscreen: Boolean = false,
    val connectedAtMs: Long = System.currentTimeMillis(),
    val lastSyncAtMs: Long = System.currentTimeMillis(),
    val isOnline: Boolean = true
)

data class AppSettings(
    val serverPort: Int = 8080,
    val requirePin: Boolean = true,
    val accessPin: String = "",
    val maxSimultaneousStreams: Int = 4,
    val thumbnailCacheMaxMb: Int = 64,
    val defaultQuality: String = "Direct Play",
    val defaultAudioOutput: AudioOutputTarget = AudioOutputTarget.DEVICE,
    val darkTheme: Boolean = true
)

data class CodecSupportResult(
    val videoSupported: Boolean,
    val audioSupported: Boolean,
    val videoDecoderName: String?,
    val audioDecoderName: String?,
    val warning: String?
)
