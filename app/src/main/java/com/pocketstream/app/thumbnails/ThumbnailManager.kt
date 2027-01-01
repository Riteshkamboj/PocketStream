package com.pocketstream.app.thumbnails

import android.content.Context
import android.graphics.*
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import com.pocketstream.app.model.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Generates video frame thumbnails lazily on demand, limits concurrent extractions to protect
 * budget Android devices, and maintains bounded RAM + disk LRU caches.
 */
class ThumbnailManager(private val context: Context) {
    private val cacheDir = File(context.cacheDir, "thumbs").apply { mkdirs() }
    private val extractionSemaphore = Semaphore(2)

    @Volatile
    var maxDiskCacheBytes: Long = 64L * 1024L * 1024L

    private val memoryCache = object : LruCache<Long, Bitmap>(calculateMemCacheKb()) {
        override fun sizeOf(key: Long, value: Bitmap): Int = value.byteCount / 1024
    }

    private fun calculateMemCacheKb(): Int {
        val maxMemKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
        return (maxMemKb / 10).coerceIn(4 * 1024, 24 * 1024)
    }

    suspend fun getThumbnailBitmap(item: MediaItem): Bitmap = withContext(Dispatchers.IO) {
        memoryCache.get(item.id)?.let { return@withContext it }

        val diskFile = File(cacheDir, "thumb_${item.id}.jpg")
        if (diskFile.exists() && diskFile.length() > 0) {
            diskFile.setLastModified(System.currentTimeMillis())
            BitmapFactory.decodeFile(diskFile.absolutePath)?.let { bmp ->
                memoryCache.put(item.id, bmp)
                return@withContext bmp
            }
        }

        val generated = extractionSemaphore.withPermit {
            // Re-check after waiting for semaphore
            memoryCache.get(item.id)?.let { return@withPermit it }
            extractVideoFrame(item) ?: createFallbackPoster(item)
        }

        memoryCache.put(item.id, generated)
        saveToDiskCache(diskFile, generated)
        generated
    }

    suspend fun getThumbnailJpegBytes(item: MediaItem): ByteArray = withContext(Dispatchers.IO) {
        val diskFile = File(cacheDir, "thumb_${item.id}.jpg")
        if (diskFile.exists() && diskFile.length() > 0) {
            diskFile.setLastModified(System.currentTimeMillis())
            return@withContext diskFile.readBytes()
        }
        val bmp = getThumbnailBitmap(item)
        ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
            out.toByteArray()
        }
    }

    private fun extractVideoFrame(item: MediaItem): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, Uri.parse(item.uri))
            val targetUs = if (item.durationMs > 20_000L) {
                (item.durationMs * 1000L) / 5L // 20% into video to skip studio logos
            } else if (item.durationMs > 2_000L) {
                1_500_000L
            } else {
                0L
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    targetUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    480,
                    270
                )
            } else {
                val full = retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                full?.let {
                    val scaled = Bitmap.createScaledBitmap(it, 480, 270, true)
                    if (scaled != it) it.recycle()
                    scaled
                }
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun createFallbackPoster(item: MediaItem): Bitmap {
        val width = 480
        val height = 270
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val hash = item.title.hashCode()
        val hue = ((hash and 0xFF) / 255f) * 360f
        val topColor = Color.HSVToColor(floatArrayOf(hue, 0.55f, 0.22f))
        val bottomColor = Color.rgb(14, 14, 20)

        val bgPaint = Paint().apply {
            shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), topColor, bottomColor, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(180, 229, 9, 20)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
        }
        val tag = item.seriesName ?: item.mediaType.name
        canvas.drawText(tag.take(24), 28f, 48f, badgePaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
        }
        val label = item.title.take(28)
        canvas.drawText(label, 28f, height - 42f, titlePaint)
        return bmp
    }

    private fun saveToDiskCache(file: File, bmp: Bitmap) {
        try {
            FileOutputStream(file).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
            }
            enforceDiskLimit()
        } catch (_: Exception) {
        }
    }

    private fun enforceDiskLimit() {
        val files = cacheDir.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxDiskCacheBytes) return
        val sorted = files.sortedBy { it.lastModified() }
        for (f in sorted) {
            if (total <= (maxDiskCacheBytes * 8) / 10) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    fun getDiskCacheSizeBytes(): Long =
        cacheDir.listFiles()?.sumOf { it.length() } ?: 0L

    fun clearCache() {
        memoryCache.evictAll()
        cacheDir.listFiles()?.forEach { it.delete() }
    }
}
