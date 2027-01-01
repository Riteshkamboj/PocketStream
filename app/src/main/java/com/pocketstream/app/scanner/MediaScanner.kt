package com.pocketstream.app.scanner

import android.content.ContentResolver
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import com.pocketstream.app.data.db.MediaRepository
import com.pocketstream.app.model.MediaItem
import com.pocketstream.app.model.SubtitleTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

data class ScanProgress(
    val isScanning: Boolean = false,
    val currentFolder: String = "",
    val filesScanned: Int = 0,
    val totalAddedOrUpdated: Int = 0,
    val errors: List<String> = emptyList()
)

class MediaScanner(
    private val context: Context,
    private val repository: MediaRepository
) {
    private val _progress = MutableStateFlow(ScanProgress())
    val progress: StateFlow<ScanProgress> = _progress.asStateFlow()

    companion object {
        val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "avi", "mov", "m4v", "webm", "3gp", "ts", "mpeg", "mpg"
        )
        val SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa")

        fun mimeTypeForExtension(ext: String): String = when (ext.lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            "ts" -> "video/mp2t"
            "mpeg", "mpg" -> "video/mpeg"
            else -> "video/*"
        }
    }

    private data class DiscoveredFile(
        val uri: Uri,
        val name: String,
        val relativePath: String,
        val parentRelativePath: String,
        val mimeType: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long
    )

    suspend fun scanAllFolders(forceFullRescan: Boolean = false): ScanProgress = withContext(Dispatchers.IO) {
        if (_progress.value.isScanning) return@withContext _progress.value

        val errors = mutableListOf<String>()
        var filesCount = 0
        var updatedCount = 0
        val folders = repository.getFolders()

        _progress.value = ScanProgress(isScanning = true, currentFolder = "Starting scan...")

        for (folder in folders) {
            val treeUri = runCatching { Uri.parse(folder.treeUri) }.getOrNull()
            if (treeUri == null) {
                errors += "Invalid folder URI: ${folder.displayName}"
                repository.updateFolderScanState(folder.treeUri, accessible = false, System.currentTimeMillis())
                continue
            }

            // Check SAF permission is still valid
            val hasPerm = context.contentResolver.persistedUriPermissions.any {
                it.uri == treeUri && it.isReadPermission
            }
            if (!hasPerm) {
                errors += "Permission revoked for folder: ${folder.displayName}"
                repository.updateFolderScanState(folder.treeUri, accessible = false, System.currentTimeMillis())
                continue
            }

            _progress.value = _progress.value.copy(currentFolder = folder.displayName)

            val discoveredVideos = mutableListOf<DiscoveredFile>()
            val discoveredSubs = mutableListOf<DiscoveredFile>()

            try {
                val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
                traverseTree(
                    resolver = context.contentResolver,
                    treeUri = treeUri,
                    docId = rootDocId,
                    currentRelPath = folder.displayName,
                    videosOut = discoveredVideos,
                    subsOut = discoveredSubs,
                    errorsOut = errors
                )
            } catch (e: SecurityException) {
                errors += "Cannot read ${folder.displayName}: permission denied"
                repository.updateFolderScanState(folder.treeUri, accessible = false, System.currentTimeMillis())
                continue
            } catch (e: Exception) {
                errors += "Error scanning ${folder.displayName}: ${e.message ?: "unknown error"}"
                repository.updateFolderScanState(folder.treeUri, accessible = false, System.currentTimeMillis())
                continue
            }

            val existingMap = repository.getMediaMapForFolder(folder.treeUri)
            val activeUris = HashSet<String>(discoveredVideos.size)

            // Group subtitles by parent folder for fast O(1) sidecar matching
            val subsByDir = discoveredSubs.groupBy { it.parentRelativePath }

            for (file in discoveredVideos) {
                val uriStr = file.uri.toString()
                activeUris.add(uriStr)
                filesCount++

                val existingMeta = existingMap[uriStr]
                val unchanged = !forceFullRescan &&
                    existingMeta != null &&
                    existingMeta.first == file.sizeBytes &&
                    existingMeta.second == file.lastModifiedMs

                val mediaId: Long = if (unchanged) {
                    repository.getMediaByUri(uriStr)?.id ?: -1L
                } else {
                    val classified = MediaClassifier.classify(file.name, file.relativePath)
                    val techMeta = extractTechnicalMetadata(file.uri)
                    val codecSupport = CodecCapabilityDetector.checkSupport(
                        techMeta.videoCodec,
                        techMeta.audioCodec
                    )

                    val ext = file.name.substringAfterLast('.', "").lowercase()
                    val resolvedMime = file.mimeType.takeIf { it.startsWith("video/") }
                        ?: mimeTypeForExtension(ext)

                    val item = MediaItem(
                        uri = uriStr,
                        folderUri = folder.treeUri,
                        relativePath = file.relativePath,
                        fileName = file.name,
                        title = classified.title,
                        mediaType = classified.mediaType,
                        seriesName = classified.seriesName,
                        seasonNumber = classified.seasonNumber,
                        episodeNumber = classified.episodeNumber,
                        episodeTitle = classified.episodeTitle,
                        releaseYear = classified.releaseYear,
                        genre = classified.genre,
                        mimeType = resolvedMime,
                        sizeBytes = file.sizeBytes,
                        lastModifiedMs = file.lastModifiedMs,
                        durationMs = techMeta.durationMs,
                        width = techMeta.width,
                        height = techMeta.height,
                        videoCodec = techMeta.videoCodec,
                        audioCodec = techMeta.audioCodec,
                        isSupportedByDevice = codecSupport.videoSupported && codecSupport.audioSupported,
                        supportWarning = codecSupport.warning
                    )
                    updatedCount++
                    repository.upsertMediaItem(item)
                }

                if (mediaId > 0) {
                    val dirVideosCount = discoveredVideos.count { it.parentRelativePath == file.parentRelativePath }
                    val candidateSubs = buildList {
                        addAll(subsByDir[file.parentRelativePath].orEmpty())
                        addAll(subsByDir["${file.parentRelativePath}/Subs"].orEmpty())
                        addAll(subsByDir["${file.parentRelativePath}/subs"].orEmpty())
                        addAll(subsByDir["${file.parentRelativePath}/Subtitles"].orEmpty())
                        addAll(subsByDir["${file.parentRelativePath}/subtitles"].orEmpty())
                    }
                    val sidecarSubs = matchSubtitles(mediaId, file.name, candidateSubs, isSingleVideoInDir = (dirVideosCount == 1))
                    val embeddedSubs = MediaTrackInspector.listEmbeddedSubtitles(context, mediaId, file.uri)
                    repository.replaceSubtitlesForMedia(mediaId, sidecarSubs + embeddedSubs)
                }

                if (filesCount % 5 == 0) {
                    _progress.value = _progress.value.copy(
                        filesScanned = filesCount,
                        totalAddedOrUpdated = updatedCount
                    )
                }
            }

            // Remove items that no longer exist in this folder
            repository.deleteMediaNotInFolderUris(folder.treeUri, activeUris)
            repository.updateFolderScanState(folder.treeUri, accessible = true, System.currentTimeMillis())
        }

        // Duplicate detection pass across entire library
        markDuplicates()
        repository.notifyChanged()

        val finalState = ScanProgress(
            isScanning = false,
            currentFolder = "",
            filesScanned = filesCount,
            totalAddedOrUpdated = updatedCount,
            errors = errors
        )
        _progress.value = finalState
        finalState
    }

    private fun traverseTree(
        resolver: ContentResolver,
        treeUri: Uri,
        docId: String,
        currentRelPath: String,
        videosOut: MutableList<DiscoveredFile>,
        subsOut: MutableList<DiscoveredFile>,
        errorsOut: MutableList<String>
    ) {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )

        try {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                while (cursor.moveToNext()) {
                    val childId = cursor.getString(idIdx) ?: continue
                    val name = cursor.getString(nameIdx) ?: continue
                    if (name.startsWith(".")) continue // skip hidden system/temp files
                    val mime = cursor.getString(mimeIdx) ?: ""
                    val size = if (cursor.isNull(sizeIdx)) 0L else cursor.getLong(sizeIdx)
                    val modified = if (cursor.isNull(modIdx)) 0L else cursor.getLong(modIdx)
                    val relPath = "$currentRelPath/$name"

                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        traverseTree(resolver, treeUri, childId, relPath, videosOut, subsOut, errorsOut)
                    } else {
                        val ext = name.substringAfterLast('.', "").lowercase()
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        if (ext in VIDEO_EXTENSIONS || mime.startsWith("video/")) {
                            videosOut += DiscoveredFile(
                                uri = docUri,
                                name = name,
                                relativePath = relPath,
                                parentRelativePath = currentRelPath,
                                mimeType = mime,
                                sizeBytes = size,
                                lastModifiedMs = modified
                            )
                        } else if (ext in SUBTITLE_EXTENSIONS) {
                            subsOut += DiscoveredFile(
                                uri = docUri,
                                name = name,
                                relativePath = relPath,
                                parentRelativePath = currentRelPath,
                                mimeType = mime,
                                sizeBytes = size,
                                lastModifiedMs = modified
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            errorsOut += "Skipped $currentRelPath: ${e.message ?: "unreadable"}"
        }
    }

    private data class TechMeta(
        val durationMs: Long = 0,
        val width: Int = 0,
        val height: Int = 0,
        val videoCodec: String? = null,
        val audioCodec: String? = null
    )

    private fun extractTechnicalMetadata(uri: Uri): TechMeta {
        var duration = 0L
        var width = 0
        var height = 0
        var videoMime: String? = null
        var audioMime: String? = null

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
        } catch (_: Exception) {
            // Non-fatal: some containers may fail MediaMetadataRetriever
        } finally {
            runCatching { retriever.release() }
        }

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoMime == null) {
                    videoMime = mime
                    if (width == 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = format.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (height == 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = format.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    if (duration == 0L && format.containsKey(MediaFormat.KEY_DURATION)) {
                        duration = format.getLong(MediaFormat.KEY_DURATION) / 1000L
                    }
                } else if (mime.startsWith("audio/") && audioMime == null) {
                    audioMime = mime
                }
            }
        } catch (_: Exception) {
            // Non-fatal: MediaExtractor may reject unsupported containers
        } finally {
            runCatching { extractor.release() }
        }

        return TechMeta(duration, width, height, videoMime, audioMime)
    }

    private fun matchSubtitles(
        mediaId: Long,
        videoFileName: String,
        dirSubs: List<DiscoveredFile>,
        isSingleVideoInDir: Boolean = false
    ): List<SubtitleTrack> {
        if (dirSubs.isEmpty()) return emptyList()
        val videoBase = videoFileName.substringBeforeLast('.').lowercase()
        val matched = mutableListOf<SubtitleTrack>()

        for (sub in dirSubs) {
            val subBase = sub.name.substringBeforeLast('.').lowercase()
            val ext = sub.name.substringAfterLast('.', "").lowercase()
            val inSubsSubfolder = sub.parentRelativePath.endsWith("/Subs", ignoreCase = true) ||
                sub.parentRelativePath.endsWith("/Subtitles", ignoreCase = true)
            val nameMatches = subBase == videoBase ||
                subBase.startsWith("$videoBase.") ||
                subBase.startsWith("$videoBase-") ||
                subBase.startsWith("${videoBase}_") ||
                (isSingleVideoInDir && (inSubsSubfolder || dirSubs.size <= 4))

            if (nameMatches) {
                val suffix = subBase.removePrefix(videoBase).trimStart('.', '-', '_')
                val lang = suffix.ifBlank { "Subtitle" }
                matched += SubtitleTrack(
                    mediaId = mediaId,
                    uri = sub.uri.toString(),
                    displayName = if (suffix.isNotBlank()) "${sub.name.substringBeforeLast('.')} ($ext)" else "Default ($ext)",
                    language = lang.uppercase(),
                    format = ext
                )
            }
        }
        return matched
    }

    private fun markDuplicates() {
        val all = repository.getAllMedia().sortedBy { it.id }
        val seenBySignature = HashMap<String, Long>()
        for (item in all) {
            val sig = if (item.durationMs > 0) {
                "${item.sizeBytes}:${item.durationMs / 1000}"
            } else {
                "${item.fileName.lowercase()}:${item.sizeBytes}"
            }
            val originalId = seenBySignature[sig]
            if (originalId == null) {
                seenBySignature[sig] = item.id
                if (item.isDuplicate) {
                    repository.upsertMediaItem(item.copy(isDuplicate = false, duplicateOfId = null))
                }
            } else if (originalId != item.id && (!item.isDuplicate || item.duplicateOfId != originalId)) {
                repository.upsertMediaItem(item.copy(isDuplicate = true, duplicateOfId = originalId))
            }
        }
    }
}
