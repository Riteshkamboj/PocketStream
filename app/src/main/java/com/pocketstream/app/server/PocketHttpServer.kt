package com.pocketstream.app.server

import android.content.Context
import android.net.Uri
import com.pocketstream.app.data.db.MediaRepository
import com.pocketstream.app.model.AudioOutputTarget
import com.pocketstream.app.model.MediaItem
import com.pocketstream.app.model.OutputMode
import com.pocketstream.app.playback.AudioStreamExtractor
import com.pocketstream.app.playback.SessionManager
import com.pocketstream.app.scanner.MediaTrackInspector
import com.pocketstream.app.scanner.SubtitleConverter
import com.pocketstream.app.thumbnails.ThumbnailManager
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight, zero-dependency embedded HTTP/1.1 + Range + WebSocket (RFC 6455) server.
 * Streams directly from Android SAF file descriptors with bounded 64KB buffers.
 */
class PocketHttpServer(
    private val context: Context,
    private val repository: MediaRepository,
    private val thumbnailManager: ThumbnailManager,
    private val sessionManager: SessionManager,
    val securityManager: SecurityManager
) {
    @Volatile
    var port: Int = 8080

    @Volatile
    var maxSimultaneousStreams: Int = 8
        set(value) {
            field = value.coerceIn(1, 24)
            streamSemaphore = Semaphore(field)
        }

    @Volatile
    private var streamSemaphore = Semaphore(8)

    private val activeStreamCount = AtomicInteger(0)
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null

    fun isRunning(): Boolean = running.get()

    fun start(listenPort: Int, maxStreams: Int) {
        if (running.get()) return
        port = listenPort.coerceIn(1024, 65535)
        maxSimultaneousStreams = maxStreams

        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress("0.0.0.0", port))
        serverSocket = ss
        running.set(true)
        workerPool = Executors.newCachedThreadPool()

        acceptThread = Thread({
            while (running.get()) {
                try {
                    val client = ss.accept()
                    if (!SecurityManager.isLocalNetworkAddress(client.inetAddress)) {
                        runCatching { client.close() }
                        continue
                    }
                    workerPool?.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }, "PocketStream-Accept").apply { start() }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        workerPool?.shutdownNow()
        workerPool = null
        acceptThread = null
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = 30_000
        runCatching {
            socket.tcpNoDelay = true
            socket.sendBufferSize = 512 * 1024
        }
        try {
            val rawIn = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val rawOut = BufferedOutputStream(socket.getOutputStream(), 256 * 1024)

            val requestLine = readLineAscii(rawIn) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                sendJsonError(rawOut, 400, "Malformed request")
                return
            }

            val method = parts[0].uppercase()
            val fullTarget = parts[1]
            val rawPath = fullTarget.substringBefore('?')
            val queryParams = parseQueryParams(fullTarget.substringAfter('?', ""))

            val headers = HashMap<String, String>()
            while (true) {
                val line = readLineAscii(rawIn) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }

            val clientIp = socket.inetAddress?.hostAddress ?: "unknown"

            // WebSocket upgrade check
            if (rawPath == "/ws" && headers["upgrade"]?.equals("websocket", ignoreCase = true) == true) {
                val token = queryParams["token"] ?: extractBearerToken(headers)
                if (!securityManager.isTokenValid(token)) {
                    sendJsonError(rawOut, 401, "Unauthorized WebSocket")
                    return
                }
                val wsKey = headers["sec-websocket-key"]
                if (wsKey.isNullOrBlank()) {
                    sendJsonError(rawOut, 400, "Missing Sec-WebSocket-Key")
                    return
                }
                handleWebSocket(socket, rawIn, rawOut, wsKey, clientIp)
                return
            }

            // Read request body if Content-Length present
            val contentLen = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 1024 * 1024) ?: 0
            val bodyBytes = if (contentLen > 0) readExactBytes(rawIn, contentLen) else ByteArray(0)

            routeHttpRequest(
                socket = socket,
                method = method,
                rawPath = rawPath,
                queryParams = queryParams,
                headers = headers,
                bodyBytes = bodyBytes,
                clientIp = clientIp,
                out = rawOut
            )
        } catch (_: Exception) {
            // Client disconnected or socket timeout
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun routeHttpRequest(
        socket: Socket,
        method: String,
        rawPath: String,
        queryParams: Map<String, String>,
        headers: Map<String, String>,
        bodyBytes: ByteArray,
        clientIp: String,
        out: OutputStream
    ) {
        // Static web-player assets (no auth required for UI shell)
        if (method == "GET" && (rawPath == "/" || rawPath == "/index.html" || rawPath == "/style.css" || rawPath == "/player.js")) {
            val assetPath = SecurityManager.sanitizeAssetPath(rawPath)
            if (assetPath == null) {
                sendJsonError(out, 403, "Forbidden path")
                return
            }
            serveAsset(out, assetPath)
            return
        }

        // Public info endpoint
        if (method == "GET" && rawPath == "/api/info") {
            val json = JSONObject().apply {
                put("name", "PocketStream")
                put("version", "1.0.0")
                put("requirePin", securityManager.requirePin)
                put("activeStreams", activeStreamCount.get())
                put("maxStreams", maxSimultaneousStreams)
            }
            sendJson(out, 200, json.toString())
            return
        }

        // PIN authentication
        if (method == "POST" && rawPath == "/api/auth") {
            val body = runCatching { JSONObject(String(bodyBytes, StandardCharsets.UTF_8)) }.getOrNull()
            val pin = body?.optString("pin")
            val token = securityManager.authenticateWithPin(pin)
            if (token == null) {
                sendJsonError(out, 401, "Invalid PIN")
            } else {
                val json = JSONObject().apply {
                    put("token", token)
                    put("requirePin", securityManager.requirePin)
                }
                sendJson(out, 200, json.toString())
            }
            return
        }

        // All remaining /api/* routes require valid token when PIN enabled
        val token = queryParams["token"] ?: extractBearerToken(headers)
        if (!securityManager.isTokenValid(token)) {
            sendJsonError(out, 401, "Authentication required")
            return
        }

        when {
            method == "GET" && rawPath == "/api/library" -> {
                val deviceId = queryParams["deviceId"]
                sendJson(out, 200, buildLibraryJson(deviceId).toString())
            }

            method == "GET" && rawPath.startsWith("/api/media/") -> {
                val id = rawPath.removePrefix("/api/media/").toLongOrNull()
                val item = id?.let { repository.getMediaById(it) }
                if (item == null) {
                    sendJsonError(out, 404, "Media not found")
                    return
                }
                sendJson(out, 200, buildMediaDetailJson(item, queryParams["deviceId"]).toString())
            }

            method == "GET" && rawPath.startsWith("/api/thumb/") -> {
                val id = rawPath.removePrefix("/api/thumb/").toLongOrNull()
                val item = id?.let { repository.getMediaById(it) }
                if (item == null) {
                    sendJsonError(out, 404, "Media not found")
                    return
                }
                val bytes = runBlocking { thumbnailManager.getThumbnailJpegBytes(item) }
                val header = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: image/jpeg\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Cache-Control: max-age=3600\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(header.toByteArray(StandardCharsets.US_ASCII))
                out.write(bytes)
                out.flush()
            }

            (method == "GET" || method == "HEAD") && rawPath.startsWith("/api/stream/") -> {
                val id = rawPath.removePrefix("/api/stream/").toLongOrNull()
                val item = id?.let { repository.getMediaById(it) }
                if (item == null) {
                    sendJsonError(out, 404, "Media not found")
                    return
                }
                streamVideoWithRange(socket, item, headers["range"], isHead = (method == "HEAD"), out = out)
            }

            method == "GET" && rawPath.startsWith("/api/stream-audio/") -> {
                val id = rawPath.removePrefix("/api/stream-audio/").toLongOrNull()
                val item = id?.let { repository.getMediaById(it) }
                if (item == null) {
                    sendJsonError(out, 404, "Media not found")
                    return
                }
                val startSec = queryParams["start"]?.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
                val trackIdx = queryParams["track"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                streamAudioOnly(socket, item, startSec, trackIdx, out)
            }

            method == "GET" && rawPath.startsWith("/api/subtitles/") -> {
                val id = rawPath.removePrefix("/api/subtitles/").toLongOrNull()
                val trackIdx = queryParams["track"]?.toIntOrNull() ?: 0
                if (id == null) {
                    sendJsonError(out, 404, "Subtitle not found")
                    return
                }
                serveSubtitleAsWebVtt(id, trackIdx, out)
            }

            method == "POST" && rawPath == "/api/progress" -> {
                val body = runCatching { JSONObject(String(bodyBytes, StandardCharsets.UTF_8)) }.getOrNull()
                if (body == null) {
                    sendJsonError(out, 400, "Invalid JSON")
                    return
                }
                val mediaId = body.optLong("mediaId", -1L)
                val deviceId = body.optString("deviceId", clientIp).ifBlank { clientIp }
                val posMs = body.optLong("positionMs", 0L)
                val durMs = body.optLong("durationMs", 0L)
                if (mediaId > 0) {
                    repository.savePlaybackProgress(mediaId, deviceId, posMs, durMs)
                }
                sendJson(out, 200, """{"ok":true}""")
            }

            method == "POST" && rawPath == "/api/favorite" -> {
                val body = runCatching { JSONObject(String(bodyBytes, StandardCharsets.UTF_8)) }.getOrNull()
                val mediaId = body?.optLong("mediaId", -1L) ?: -1L
                val favorite = body?.optBoolean("favorite", false) ?: false
                if (mediaId > 0) repository.setFavorite(mediaId, favorite)
                sendJson(out, 200, """{"ok":true,"favorite":$favorite}""")
            }

            else -> sendJsonError(out, 404, "Not found")
        }
    }

    private fun streamVideoWithRange(
        socket: Socket,
        item: MediaItem,
        rangeHeader: String?,
        isHead: Boolean,
        out: OutputStream
    ) {
        if (!streamSemaphore.tryAcquire()) {
            sendJsonError(out, 429, "Max simultaneous streams ($maxSimultaneousStreams) reached")
            return
        }
        activeStreamCount.incrementAndGet()
        try {
            socket.soTimeout = 0 // Allow long-running streaming reads
            val uri = Uri.parse(item.uri)
            val afd = context.contentResolver.openAssetFileDescriptor(uri, "r")
            if (afd == null) {
                sendJsonError(out, 404, "Cannot open media file (permission or missing file)")
                return
            }

            afd.use { descriptor ->
                val actualLength = if (descriptor.length > 0) descriptor.length else item.sizeBytes
                if (actualLength <= 0) {
                    sendJsonError(out, 500, "Unknown media length")
                    return
                }

                when (val parsed = HttpRangeParser.parse(rangeHeader, actualLength)) {
                    is HttpRangeParser.ParseResult.InvalidRange -> {
                        val header = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                            "Content-Range: bytes */$actualLength\r\n" +
                            "Connection: close\r\n\r\n"
                        out.write(header.toByteArray(StandardCharsets.US_ASCII))
                        out.flush()
                    }

                    is HttpRangeParser.ParseResult.NoRange -> {
                        val header = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: ${item.mimeType}\r\n" +
                            "Content-Length: $actualLength\r\n" +
                            "Accept-Ranges: bytes\r\n" +
                            "Cache-Control: no-cache\r\n" +
                            "Connection: close\r\n\r\n"
                        out.write(header.toByteArray(StandardCharsets.US_ASCII))
                        out.flush()
                        if (!isHead) {
                            streamFileSlice(descriptor.createInputStream(), 0L, actualLength, out)
                        }
                    }

                    is HttpRangeParser.ParseResult.ValidRange -> {
                        val r = parsed.range
                        val header = "HTTP/1.1 206 Partial Content\r\n" +
                            "Content-Type: ${item.mimeType}\r\n" +
                            "Content-Length: ${r.contentLength}\r\n" +
                            "Content-Range: ${r.toContentRangeHeader()}\r\n" +
                            "Accept-Ranges: bytes\r\n" +
                            "Cache-Control: no-cache\r\n" +
                            "Connection: close\r\n\r\n"
                        out.write(header.toByteArray(StandardCharsets.US_ASCII))
                        out.flush()
                        if (!isHead) {
                            streamFileSlice(descriptor.createInputStream(), r.start, r.contentLength, out)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Client closed connection during seek/stop — completely normal
        } finally {
            activeStreamCount.decrementAndGet()
            streamSemaphore.release()
        }
    }

    private fun streamFileSlice(
        fis: FileInputStream,
        startOffset: Long,
        bytesToSend: Long,
        out: OutputStream
    ) {
        fis.use { stream ->
            if (startOffset > 0) {
                try {
                    stream.channel.position(startOffset)
                } catch (_: Exception) {
                    var remainingSkip = startOffset
                    while (remainingSkip > 0) {
                        val skipped = stream.skip(remainingSkip)
                        if (skipped <= 0) break
                        remainingSkip -= skipped
                    }
                }
            }

            // Bounded 256 KB buffer keeps RAM flat while feeding 1080p/4K bitrates smoothly
            val buffer = ByteArray(256 * 1024)
            var remaining = bytesToSend
            while (remaining > 0 && running.get()) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = stream.read(buffer, 0, toRead)
                if (read == -1) break
                out.write(buffer, 0, read)
                remaining -= read
            }
            out.flush()
        }
    }

    private fun streamAudioOnly(
        socket: Socket,
        item: MediaItem,
        startSeconds: Double,
        audioOrderIndex: Int,
        out: OutputStream
    ) {
        if (!streamSemaphore.tryAcquire()) {
            sendJsonError(out, 429, "Max simultaneous streams reached")
            return
        }
        activeStreamCount.incrementAndGet()
        try {
            socket.soTimeout = 0
            AudioStreamExtractor.streamAudioOnly(
                context = context,
                uri = Uri.parse(item.uri),
                startSeconds = startSeconds,
                audioOrderIndex = audioOrderIndex,
                isConnectionAlive = { running.get() && !socket.isClosed },
                writeHttpHeaders = { contentType ->
                    val header = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: $contentType\r\n" +
                        "Cache-Control: no-cache\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(header.toByteArray(StandardCharsets.US_ASCII))
                    out.flush()
                },
                output = out
            )
        } catch (_: Exception) {
            // Normal disconnect
        } finally {
            activeStreamCount.decrementAndGet()
            streamSemaphore.release()
        }
    }

    private fun getResolvedSubtitles(item: MediaItem): List<com.pocketstream.app.model.SubtitleTrack> {
        val dbSubs = repository.getSubtitlesForMedia(item.id)
        if (dbSubs.any { it.uri.startsWith("embedded://") }) return dbSubs
        val embedded = MediaTrackInspector.listEmbeddedSubtitles(context, item.id, Uri.parse(item.uri))
        return if (embedded.isEmpty()) dbSubs else dbSubs + embedded
    }

    private fun serveSubtitleAsWebVtt(mediaId: Long, trackIndex: Int, out: OutputStream) {
        val item = repository.getMediaById(mediaId)
        val tracks = if (item != null) getResolvedSubtitles(item) else repository.getSubtitlesForMedia(mediaId)
        val track = tracks.getOrNull(trackIndex)
        if (track == null || item == null) {
            sendJsonError(out, 404, "Subtitle track not found")
            return
        }
        try {
            val vtt = if (track.uri.startsWith("embedded://")) {
                val extTrackIdx = track.uri.removePrefix("embedded://").toIntOrNull() ?: -1
                MediaTrackInspector.extractEmbeddedSubtitleWebVtt(
                    context = context,
                    mediaUri = Uri.parse(item.uri),
                    extractorTrackIndex = extTrackIdx,
                    format = track.format
                )
            } else {
                val raw = context.contentResolver.openInputStream(Uri.parse(track.uri))?.use {
                    it.bufferedReader(StandardCharsets.UTF_8).readText()
                } ?: ""
                SubtitleConverter.toWebVtt(raw, track.format)
            }
            val bytes = vtt.toByteArray(StandardCharsets.UTF_8)
            val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/vtt; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            out.write(header.toByteArray(StandardCharsets.US_ASCII))
            out.write(bytes)
            out.flush()
        } catch (_: Exception) {
            sendJsonError(out, 500, "Failed to parse subtitle file")
        }
    }

    private fun handleWebSocket(
        socket: Socket,
        rawIn: InputStream,
        rawOut: OutputStream,
        wsKey: String,
        clientIp: String
    ) {
        socket.soTimeout = 0
        rawOut.write(WebSocketHandler.buildHandshakeResponse(wsKey))
        rawOut.flush()

        var registeredSessionId: String? = null
        try {
            while (running.get() && !socket.isClosed) {
                val frame = WebSocketHandler.readFrame(rawIn) ?: break
                when (frame.opcode) {
                    WebSocketHandler.OPCODE_CLOSE -> {
                        WebSocketHandler.writeClose(rawOut)
                        break
                    }
                    WebSocketHandler.OPCODE_PING -> {
                        WebSocketHandler.writePong(rawOut, frame.payload)
                    }
                    WebSocketHandler.OPCODE_TEXT -> {
                        val json = runCatching { JSONObject(frame.text) }.getOrNull() ?: continue
                        val type = json.optString("type")
                        val sid = json.optString("sessionId").ifBlank { null }

                        if (sid != null && registeredSessionId == null) {
                            registeredSessionId = sid
                            sessionManager.registerWebSocket(sid, rawOut)
                        }

                        when (type) {
                            "SYNC_PING" -> {
                                val pong = JSONObject().apply {
                                    put("type", "SYNC_PONG")
                                    put("clientTs", json.optLong("clientTs", 0L))
                                    put("serverTs", System.currentTimeMillis())
                                }
                                WebSocketHandler.writeText(rawOut, pong.toString())
                            }
                            "REGISTER", "STATE_UPDATE", "SYNC_TICK" -> {
                                val sessionId = sid ?: continue
                                sessionManager.upsertSessionState(
                                    sessionId = sessionId,
                                    deviceName = json.optString("deviceName").ifBlank { null },
                                    deviceType = json.optString("deviceType").ifBlank { null },
                                    clientIp = clientIp,
                                    mediaId = json.optLong("mediaId", -1L).takeIf { it > 0 },
                                    positionMs = if (json.has("positionMs")) json.optLong("positionMs") else null,
                                    durationMs = if (json.has("durationMs")) json.optLong("durationMs") else null,
                                    speed = if (json.has("speed")) json.optDouble("speed", 1.0).toFloat() else null,
                                    isPlaying = if (json.has("isPlaying")) json.optBoolean("isPlaying") else null,
                                    volume = if (json.has("volume")) json.optDouble("volume", 1.0).toFloat() else null,
                                    outputMode = if (json.has("outputMode")) OutputMode.fromWire(json.optString("outputMode")) else null,
                                    audioOutputTarget = if (json.has("audioOutputTarget")) AudioOutputTarget.fromWire(json.optString("audioOutputTarget")) else null,
                                    audioTrackIndex = if (json.has("audioTrackIndex")) json.optInt("audioTrackIndex") else null,
                                    audioDelayMs = if (json.has("audioDelayMs")) json.optLong("audioDelayMs") else null,
                                    subtitleIndex = if (json.has("subtitleIndex")) json.optInt("subtitleIndex") else null,
                                    isFullscreen = if (json.has("isFullscreen")) json.optBoolean("isFullscreen") else null,
                                    clientTimestampMs = json.optLong("clientTimestampMs", 0L),
                                    clearMedia = json.optBoolean("clearMedia", false)
                                )
                            }
                            "REMOTE_COMMAND" -> {
                                val targetSid = json.optString("targetSessionId")
                                val payload = json.optJSONObject("payload")
                                if (targetSid.isNotBlank() && payload != null) {
                                    sessionManager.sendCommand(targetSid, payload)
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Disconnected
        } finally {
            registeredSessionId?.let { sessionManager.unregisterWebSocket(it) }
        }
    }

    private fun buildLibraryJson(deviceId: String?): JSONObject {
        val movies = repository.getMovies()
        val series = repository.getTvSeriesGroups()
        val unknown = repository.getUnknownVideos()
        val recent = repository.getRecentlyAdded(20)
        val favorites = repository.getFavorites()
        val continueList = repository.getContinueWatching(deviceId, 20)

        return JSONObject().apply {
            put("movies", JSONArray().apply { movies.forEach { put(mediaToJson(it)) } })
            put("unknown", JSONArray().apply { unknown.forEach { put(mediaToJson(it)) } })
            put("recentlyAdded", JSONArray().apply { recent.forEach { put(mediaToJson(it)) } })
            put("favorites", JSONArray().apply { favorites.forEach { put(mediaToJson(it)) } })
            put("continueWatching", JSONArray().apply {
                continueList.forEach { cw ->
                    put(mediaToJson(cw.media).apply {
                        put("resumePositionMs", cw.history.positionMs)
                        put("progressPercent", cw.history.progressPercent)
                    })
                }
            })
            put("series", JSONArray().apply {
                series.forEach { group ->
                    put(JSONObject().apply {
                        put("seriesName", group.seriesName)
                        put("representativeMediaId", group.representativeMediaId)
                        put("totalEpisodes", group.totalEpisodes)
                        put("genre", group.genre ?: JSONObject.NULL)
                        put("releaseYear", group.releaseYear ?: JSONObject.NULL)
                        put("seasons", JSONArray().apply {
                            group.seasons.forEach { (seasonNum, eps) ->
                                put(JSONObject().apply {
                                    put("seasonNumber", seasonNum)
                                    put("episodes", JSONArray().apply {
                                        eps.forEach { put(mediaToJson(it)) }
                                    })
                                })
                            }
                        })
                    })
                }
            })
        }
    }

    private fun buildMediaDetailJson(item: MediaItem, deviceId: String?): JSONObject {
        val subs = getResolvedSubtitles(item)
        val audioTracks = MediaTrackInspector.listAudioTracks(context, Uri.parse(item.uri))
        val history = repository.getPlaybackHistory(item.id, deviceId)
        val obj = mediaToJson(item)
        obj.put("resumePositionMs", history?.positionMs ?: 0L)
        obj.put("watched", history?.watched ?: false)
        obj.put("audioTracks", JSONArray().apply {
            audioTracks.forEach { a ->
                put(JSONObject().apply {
                    put("index", a.index)
                    put("language", a.language)
                    put("label", a.label)
                    put("codec", a.codec)
                    put("channels", a.channels)
                })
            }
        })
        obj.put("subtitles", JSONArray().apply {
            subs.forEachIndexed { idx, s ->
                put(JSONObject().apply {
                    put("index", idx)
                    put("displayName", s.displayName)
                    put("language", s.language)
                    put("format", s.format)
                })
            }
        })

        // Provide prev/next episode IDs when inside a series
        if (item.seriesName != null) {
            val seriesEps = repository.getTvSeriesGroups()
                .firstOrNull { it.seriesName == item.seriesName }
                ?.seasons?.values?.flatten().orEmpty()
            val pos = seriesEps.indexOfFirst { it.id == item.id }
            if (pos >= 0) {
                obj.put("prevMediaId", seriesEps.getOrNull(pos - 1)?.id ?: JSONObject.NULL)
                obj.put("nextMediaId", seriesEps.getOrNull(pos + 1)?.id ?: JSONObject.NULL)
            }
        }
        return obj
    }

    private fun mediaToJson(item: MediaItem): JSONObject = JSONObject().apply {
        put("id", item.id)
        put("title", item.title)
        put("fileName", item.fileName)
        put("mediaType", item.mediaType.dbValue)
        put("seriesName", item.seriesName ?: JSONObject.NULL)
        put("seasonNumber", item.seasonNumber ?: JSONObject.NULL)
        put("episodeNumber", item.episodeNumber ?: JSONObject.NULL)
        put("episodeTitle", item.episodeTitle ?: JSONObject.NULL)
        put("releaseYear", item.releaseYear ?: JSONObject.NULL)
        put("genre", item.genre ?: JSONObject.NULL)
        put("mimeType", item.mimeType)
        put("sizeBytes", item.sizeBytes)
        put("durationMs", item.durationMs)
        put("width", item.width)
        put("height", item.height)
        put("resolutionLabel", item.resolutionLabel)
        put("durationLabel", item.durationLabel)
        put("isFavorite", item.isFavorite)
        put("isSupportedByDevice", item.isSupportedByDevice)
        put("supportWarning", item.supportWarning ?: JSONObject.NULL)
    }

    private fun serveAsset(out: OutputStream, assetPath: String) {
        val bytes = try {
            context.assets.open(assetPath).use { it.readBytes() }
        } catch (_: Exception) {
            sendJsonError(out, 404, "Asset not found")
            return
        }
        val contentType = when {
            assetPath.endsWith(".html") -> "text/html; charset=utf-8"
            assetPath.endsWith(".css") -> "text/css; charset=utf-8"
            assetPath.endsWith(".js") -> "application/javascript; charset=utf-8"
            else -> "application/octet-stream"
        }
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-cache\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun sendJson(out: OutputStream, status: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val statusText = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            429 -> "Too Many Requests"
            else -> "Internal Server Error"
        }
        val header = "HTTP/1.1 $status $statusText\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun sendJsonError(out: OutputStream, status: Int, message: String) {
        val payload = JSONObject().put("error", message).toString()
        sendJson(out, status, payload)
    }

    private fun extractBearerToken(headers: Map<String, String>): String? {
        val auth = headers["authorization"] ?: return null
        return if (auth.startsWith("Bearer ", ignoreCase = true)) {
            auth.substring(7).trim()
        } else null
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = HashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun readLineAscii(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 8192) throw IOException("Header line too long")
        }
        return sb.toString()
    }

    private fun readExactBytes(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val r = input.read(buf, off, count - off)
            if (r == -1) break
            off += r
        }
        return buf
    }
}
