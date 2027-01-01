package com.pocketstream.app.playback

import com.pocketstream.app.data.db.MediaRepository
import com.pocketstream.app.model.AudioOutputTarget
import com.pocketstream.app.model.DeviceSession
import com.pocketstream.app.model.OutputMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class SessionManager(
    private val repository: MediaRepository,
    private val audioSyncEngine: AndroidAudioSyncEngine
) {
    companion object {
        const val LOCAL_PHONE_SESSION_ID = "local-android-host"
    }

    private val sessions = ConcurrentHashMap<String, DeviceSession>()
    private val wsClients = ConcurrentHashMap<String, OutputStream>()
    private val wsWriteExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PocketStream-WsWrite").apply { isDaemon = true }
    }

    private val _sessionList = MutableStateFlow<List<DeviceSession>>(emptyList())
    val sessionList: StateFlow<List<DeviceSession>> = _sessionList.asStateFlow()

    @Volatile
    var localPlayerCommandListener: ((commandJson: JSONObject) -> Unit)? = null

    init {
        sessions[LOCAL_PHONE_SESSION_ID] = DeviceSession(
            sessionId = LOCAL_PHONE_SESSION_ID,
            deviceName = "Android Phone (Local Player)",
            deviceType = "LocalPhone",
            clientIp = "127.0.0.1"
        )
        publishSnapshot()
    }

    fun registerWebSocket(sessionId: String, output: OutputStream) {
        wsClients[sessionId] = output
    }

    fun unregisterWebSocket(sessionId: String) {
        wsClients.remove(sessionId)
        val existing = sessions[sessionId] ?: return
        sessions[sessionId] = existing.copy(isOnline = false, isPlaying = false)
        if (audioSyncEngine.state.value.linkedSessionId == sessionId) {
            audioSyncEngine.stop()
        }
        publishSnapshot()
    }

    fun upsertSessionState(
        sessionId: String,
        deviceName: String?,
        deviceType: String?,
        clientIp: String,
        mediaId: Long?,
        positionMs: Long?,
        durationMs: Long?,
        speed: Float?,
        isPlaying: Boolean?,
        volume: Float?,
        outputMode: OutputMode?,
        audioOutputTarget: AudioOutputTarget?,
        audioTrackIndex: Int? = null,
        audioDelayMs: Long? = null,
        subtitleIndex: Int?,
        isFullscreen: Boolean?,
        clientTimestampMs: Long = 0L,
        clearMedia: Boolean = false
    ): DeviceSession {
        val prev = sessions[sessionId]
        val resolvedMediaId = if (clearMedia) null else (mediaId ?: prev?.mediaId)
        val mediaItem = resolvedMediaId?.let { repository.getMediaById(it) }
        val nowMs = System.currentTimeMillis()
        // Calibrate wall-clock difference between remote browser and phone
        val computedOffset = if (clientTimestampMs > 0L) (nowMs - clientTimestampMs) else (prev?.clockOffsetMs ?: 0L)

        val updated = DeviceSession(
            sessionId = sessionId,
            deviceName = deviceName?.ifBlank { null } ?: prev?.deviceName ?: "Browser ($clientIp)",
            deviceType = deviceType?.ifBlank { null } ?: prev?.deviceType ?: "Browser",
            clientIp = clientIp,
            mediaId = resolvedMediaId,
            mediaTitle = if (clearMedia) null else (mediaItem?.title ?: prev?.mediaTitle),
            positionMs = if (clearMedia) 0L else (positionMs ?: prev?.positionMs ?: 0L),
            durationMs = if (clearMedia) 0L else (durationMs ?: mediaItem?.durationMs ?: prev?.durationMs ?: 0L),
            speed = speed ?: prev?.speed ?: 1.0f,
            isPlaying = if (clearMedia) false else (isPlaying ?: prev?.isPlaying ?: false),
            volume = volume ?: prev?.volume ?: 1.0f,
            outputMode = outputMode ?: prev?.outputMode ?: OutputMode.VIDEO_AUDIO,
            audioOutputTarget = audioOutputTarget ?: prev?.audioOutputTarget ?: AudioOutputTarget.DEVICE,
            audioTrackIndex = audioTrackIndex ?: prev?.audioTrackIndex ?: 0,
            audioDelayMs = audioDelayMs ?: prev?.audioDelayMs ?: 0L,
            clockOffsetMs = computedOffset,
            subtitleIndex = subtitleIndex ?: prev?.subtitleIndex ?: -1,
            isFullscreen = isFullscreen ?: prev?.isFullscreen ?: false,
            connectedAtMs = prev?.connectedAtMs ?: nowMs,
            lastSyncAtMs = nowMs,
            isOnline = true
        )
        sessions[sessionId] = updated

        if (updated.mediaId != null && updated.positionMs > 0) {
            repository.savePlaybackProgress(
                mediaId = updated.mediaId,
                deviceId = updated.sessionId,
                positionMs = updated.positionMs,
                durationMs = updated.durationMs
            )
        }

        handleAndroidAudioRouting(updated, clientTimestampMs)
        publishSnapshot()
        return updated
    }

    private fun handleAndroidAudioRouting(session: DeviceSession, clientTimestampMs: Long) {
        if (session.sessionId == LOCAL_PHONE_SESSION_ID) return

        if (session.audioOutputTarget == AudioOutputTarget.ANDROID_HOST &&
            session.outputMode != OutputMode.DISABLED &&
            session.mediaId != null
        ) {
            val media = repository.getMediaById(session.mediaId)
            if (media != null) {
                audioSyncEngine.startOrSync(
                    mediaId = media.id,
                    uriString = media.uri,
                    title = media.title,
                    linkedSession = session.sessionId,
                    remotePositionMs = session.positionMs,
                    remoteSpeed = session.speed,
                    isPlaying = session.isPlaying,
                    remoteTimestampMs = clientTimestampMs,
                    clockOffsetMs = session.clockOffsetMs,
                    audioTrackIndex = session.audioTrackIndex,
                    audioDelayMs = session.audioDelayMs,
                    applyPcDisplayLag = true
                )
                audioSyncEngine.setVolume(session.volume)
            }
        } else if (audioSyncEngine.state.value.linkedSessionId == session.sessionId) {
            audioSyncEngine.stop()
        }
    }

    fun sendCommand(sessionId: String, command: JSONObject): Boolean {
        if (sessionId == LOCAL_PHONE_SESSION_ID) {
            localPlayerCommandListener?.invoke(command)
            return true
        }

        val session = sessions[sessionId]
        val action = command.optString("action")

        if (session != null) {
            var next = session
            when (action) {
                "PLAY" -> next = session.copy(isPlaying = true)
                "PAUSE" -> next = session.copy(isPlaying = false)
                "STOP" -> next = session.copy(isPlaying = false, mediaId = null, mediaTitle = null, positionMs = 0L)
                "SEEK" -> next = session.copy(positionMs = command.optLong("positionMs", session.positionMs).coerceAtLeast(0L))
                "SEEK_DELTA" -> next = session.copy(positionMs = (session.positionMs + command.optLong("deltaMs", 0L)).coerceAtLeast(0L))
                "SET_VOLUME" -> next = session.copy(volume = command.optDouble("volume", session.volume.toDouble()).toFloat().coerceIn(0f, 1f))
                "SET_OUTPUT_MODE" -> next = session.copy(outputMode = OutputMode.fromWire(command.optString("outputMode")))
                "SET_AUDIO_TARGET" -> {
                    val target = AudioOutputTarget.fromWire(command.optString("audioOutputTarget"))
                    val mode = when {
                        target == AudioOutputTarget.ANDROID_HOST && session.outputMode == OutputMode.VIDEO_AUDIO -> OutputMode.VIDEO_ONLY
                        target == AudioOutputTarget.DEVICE && session.outputMode == OutputMode.VIDEO_ONLY -> OutputMode.VIDEO_AUDIO
                        else -> session.outputMode
                    }
                    next = session.copy(audioOutputTarget = target, outputMode = mode)
                }
                "SET_AUDIO_TRACK" -> next = session.copy(audioTrackIndex = command.optInt("audioTrackIndex", 0).coerceAtLeast(0))
                "SET_AUDIO_DELAY" -> next = session.copy(audioDelayMs = command.optLong("audioDelayMs", 0L).coerceIn(-1500L, 1500L))
                "SET_SUBTITLE" -> next = session.copy(subtitleIndex = command.optInt("subtitleIndex", -1))
            }
            if (next !== session) {
                sessions[sessionId] = next
                handleAndroidAudioRouting(next, System.currentTimeMillis() - next.clockOffsetMs)
                publishSnapshot()
            }
        }

        val out = wsClients[sessionId] ?: return false
        val envelope = JSONObject().apply {
            put("type", "COMMAND")
            put("sessionId", sessionId)
            put("payload", command)
        }.toString()

        wsWriteExecutor.execute {
            try {
                com.pocketstream.app.server.WebSocketHandler.writeText(out, envelope)
            } catch (_: Exception) {
                unregisterWebSocket(sessionId)
            }
        }
        return true
    }

    fun getSession(sessionId: String): DeviceSession? = sessions[sessionId]

    fun getActiveSessions(): List<DeviceSession> =
        sessions.values
            .filter { it.isOnline || it.sessionId == LOCAL_PHONE_SESSION_ID }
            .sortedWith(
                compareByDescending<DeviceSession> { it.sessionId != LOCAL_PHONE_SESSION_ID && it.mediaId != null }
                    .thenByDescending { it.sessionId != LOCAL_PHONE_SESSION_ID }
                    .thenByDescending { it.lastSyncAtMs }
            )

    fun removeOfflineSessions() {
        val cutoff = System.currentTimeMillis() - 5 * 60 * 1000L
        val toRemove = sessions.values.filter {
            it.sessionId != LOCAL_PHONE_SESSION_ID && !it.isOnline && it.lastSyncAtMs < cutoff
        }.map { it.sessionId }
        toRemove.forEach { sessions.remove(it) }
        publishSnapshot()
    }

    private fun publishSnapshot() {
        _sessionList.value = getActiveSessions()
    }
}
