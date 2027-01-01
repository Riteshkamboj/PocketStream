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

/**
 * Coordinates independent playback sessions across connected devices (PC, tablets, phones),
 * the local Android player, and the AndroidAudioSyncEngine when audio is routed to the phone.
 */
class SessionManager(
    private val repository: MediaRepository,
    private val audioSyncEngine: AndroidAudioSyncEngine
) {
    companion object {
        const val LOCAL_PHONE_SESSION_ID = "local-android-host"
    }

    private val sessions = ConcurrentHashMap<String, DeviceSession>()
    private val wsClients = ConcurrentHashMap<String, OutputStream>()

    private val _sessionList = MutableStateFlow<List<DeviceSession>>(emptyList())
    val sessionList: StateFlow<List<DeviceSession>> = _sessionList.asStateFlow()

    // Listener for LocalPlayerActivity so remote control can also control the phone's own player
    @Volatile
    var localPlayerCommandListener: ((commandJson: JSONObject) -> Unit)? = null

    init {
        // Register local phone session slot
        sessions[LOCAL_PHONE_SESSION_ID] = DeviceSession(
            sessionId = LOCAL_PHONE_SESSION_ID,
            deviceName = "This Android Phone",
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
        // If this session was driving Android host audio, pause/stop sync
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
        subtitleIndex: Int?,
        isFullscreen: Boolean?,
        clientTimestampMs: Long = 0L
    ): DeviceSession {
        val prev = sessions[sessionId]
        val resolvedMediaId = mediaId ?: prev?.mediaId
        val mediaItem = resolvedMediaId?.let { repository.getMediaById(it) }

        val updated = DeviceSession(
            sessionId = sessionId,
            deviceName = deviceName?.ifBlank { null } ?: prev?.deviceName ?: "Browser ($clientIp)",
            deviceType = deviceType?.ifBlank { null } ?: prev?.deviceType ?: "Browser",
            clientIp = clientIp,
            mediaId = resolvedMediaId,
            mediaTitle = mediaItem?.title ?: prev?.mediaTitle,
            positionMs = positionMs ?: prev?.positionMs ?: 0L,
            durationMs = durationMs ?: mediaItem?.durationMs ?: prev?.durationMs ?: 0L,
            speed = speed ?: prev?.speed ?: 1.0f,
            isPlaying = isPlaying ?: prev?.isPlaying ?: false,
            volume = volume ?: prev?.volume ?: 1.0f,
            outputMode = outputMode ?: prev?.outputMode ?: OutputMode.VIDEO_AUDIO,
            audioOutputTarget = audioOutputTarget ?: prev?.audioOutputTarget ?: AudioOutputTarget.DEVICE,
            subtitleIndex = subtitleIndex ?: prev?.subtitleIndex ?: -1,
            isFullscreen = isFullscreen ?: prev?.isFullscreen ?: false,
            connectedAtMs = prev?.connectedAtMs ?: System.currentTimeMillis(),
            lastSyncAtMs = System.currentTimeMillis(),
            isOnline = true
        )
        sessions[sessionId] = updated

        // Persist playback history per device when meaningful progress exists
        if (updated.mediaId != null && updated.positionMs > 0) {
            repository.savePlaybackProgress(
                mediaId = updated.mediaId,
                deviceId = updated.sessionId,
                positionMs = updated.positionMs,
                durationMs = updated.durationMs
            )
        }

        // Sync Android Audio Engine if this session outputs audio to Android Phone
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
                    clockOffsetMs = 0L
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

        // Apply optimistic audio sync update immediately when controlling a session routed to phone
        val session = sessions[sessionId]
        val action = command.optString("action")
        if (session != null && session.audioOutputTarget == AudioOutputTarget.ANDROID_HOST) {
            when (action) {
                "PAUSE" -> session.mediaId?.let { mid ->
                    repository.getMediaById(mid)?.let { m ->
                        audioSyncEngine.startOrSync(
                            mid, m.uri, m.title, sessionId,
                            session.positionMs, session.speed, false, System.currentTimeMillis(), 0L
                        )
                    }
                }
                "PLAY" -> session.mediaId?.let { mid ->
                    repository.getMediaById(mid)?.let { m ->
                        audioSyncEngine.startOrSync(
                            mid, m.uri, m.title, sessionId,
                            session.positionMs, session.speed, true, System.currentTimeMillis(), 0L
                        )
                    }
                }
                "STOP" -> audioSyncEngine.stop()
                "SET_AUDIO_TARGET" -> {
                    val target = AudioOutputTarget.fromWire(command.optString("audioOutputTarget"))
                    if (target != AudioOutputTarget.ANDROID_HOST) {
                        audioSyncEngine.stop()
                    }
                }
                "SET_VOLUME" -> audioSyncEngine.setVolume(command.optDouble("volume", 1.0).toFloat())
            }
        }

        val out = wsClients[sessionId] ?: return false
        return try {
            val envelope = JSONObject().apply {
                put("type", "COMMAND")
                put("sessionId", sessionId)
                put("payload", command)
            }
            com.pocketstream.app.server.WebSocketHandler.writeText(out, envelope.toString())
            true
        } catch (_: Exception) {
            unregisterWebSocket(sessionId)
            false
        }
    }

    fun getSession(sessionId: String): DeviceSession? = sessions[sessionId]

    fun getActiveSessions(): List<DeviceSession> =
        sessions.values.filter { it.isOnline || it.sessionId == LOCAL_PHONE_SESSION_ID }
            .sortedByDescending { it.lastSyncAtMs }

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
