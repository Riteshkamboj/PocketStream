package com.pocketstream.app.playback

import android.content.Context
import android.media.*
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.abs

data class AudioSyncState(
    val active: Boolean = false,
    val mediaId: Long? = null,
    val mediaTitle: String = "",
    val linkedSessionId: String? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val driftMs: Long = 0L,
    val audioTrackIndex: Int = 0,
    val audioDelayMs: Long = 0L,
    val error: String? = null
)

/**
 * Plays ONLY the audio track of a local media URI synchronized to a remote session's clock.
 *
 * Uses monotonic SystemClock.elapsedRealtime() anchoring (immune to PC-vs-Android wall-clock
 * differences), OnSeekCompleteListener precision seeking, and 260ms PC browser display lag
 * compensation (plus user-tunable audioDelayMs) so phone audio aligns tightly with PC video.
 */
class AndroidAudioSyncEngine(private val context: Context) {

    companion object {
        // Default PC browser decode + GPU compositor + monitor lag behind videoEl.currentTime
        const val DEFAULT_PC_DISPLAY_LAG_MS = 260L
        private const val HARD_RESYNC_DRIFT_MS = 280L
        private const val FINE_RESYNC_DRIFT_MS = 110L
    }

    private val _state = MutableStateFlow(AudioSyncState())
    val state: StateFlow<AudioSyncState> = _state.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lifecycleLock = Any()

    @Volatile
    private var currentMediaId: Long? = null

    @Volatile
    private var currentUri: Uri? = null

    @Volatile
    private var currentTitle: String = ""

    @Volatile
    private var linkedSessionId: String? = null

    @Volatile
    private var desiredPlaying: Boolean = false

    @Volatile
    private var desiredSpeed: Float = 1.0f

    @Volatile
    private var volume: Float = 1.0f

    @Volatile
    private var desiredAudioTrackIndex: Int = 0

    @Volatile
    private var desiredAudioDelayMs: Long = 0L

    // Monotonic anchor of the remote playback timeline on arrival
    @Volatile
    private var anchorRemotePosMs: Long = 0L

    @Volatile
    private var anchorArrivalMonoMs: Long = 0L

    @Volatile
    private var applyPcLagFlag: Boolean = true

    @Volatile
    private var consecutiveDriftHits: Int = 0

    private val seekInProgress = AtomicBoolean(false)

    @Volatile
    private var mediaPlayer: MediaPlayer? = null

    @Volatile
    private var playerPrepared: Boolean = false

    // Fallback MediaCodec pipeline state
    private val codecRunning = AtomicBoolean(false)
    private val codecSeekTargetUs = AtomicLong(-1L)
    @Volatile
    private var codecWorkerThread: Thread? = null
    @Volatile
    private var codecAudioTrackRef: AudioTrack? = null
    @Volatile
    private var codecLastPositionUs: Long = 0L
    @Volatile
    private var usingCodecFallback: Boolean = false

    fun startOrSync(
        mediaId: Long,
        uriString: String,
        title: String,
        linkedSession: String?,
        remotePositionMs: Long,
        remoteSpeed: Float,
        isPlaying: Boolean,
        remoteTimestampMs: Long,
        clockOffsetMs: Long,
        audioTrackIndex: Int = 0,
        audioDelayMs: Long = 0L,
        applyPcDisplayLag: Boolean = true
    ) {
        val nowMono = SystemClock.elapsedRealtime()
        synchronized(lifecycleLock) {
            linkedSessionId = linkedSession
            currentTitle = title
            desiredPlaying = isPlaying
            desiredSpeed = remoteSpeed.coerceIn(0.5f, 2.0f)
            applyPcLagFlag = applyPcDisplayLag

            val trackChanged = desiredAudioTrackIndex != audioTrackIndex
            val delayChanged = desiredAudioDelayMs != audioDelayMs
            desiredAudioTrackIndex = audioTrackIndex.coerceAtLeast(0)
            desiredAudioDelayMs = audioDelayMs

            // Anchor directly on monotonic arrival time (zero wall-clock skew!)
            anchorRemotePosMs = remotePositionMs.coerceAtLeast(0L)
            anchorArrivalMonoMs = nowMono

            val targetPosMs = computeAlignedTargetMs(nowMono)

            val needReload = currentMediaId != mediaId ||
                (usingCodecFallback && trackChanged) ||
                (!usingCodecFallback && mediaPlayer == null) ||
                (usingCodecFallback && !codecRunning.get())

            if (needReload) {
                stopInternal()
                currentMediaId = mediaId
                val uri = Uri.parse(uriString)
                currentUri = uri
                usingCodecFallback = false
                consecutiveDriftHits = 0
                seekInProgress.set(false)
                _state.value = AudioSyncState(
                    active = true,
                    mediaId = mediaId,
                    mediaTitle = title,
                    linkedSessionId = linkedSession,
                    isPlaying = isPlaying,
                    positionMs = targetPosMs,
                    audioTrackIndex = desiredAudioTrackIndex,
                    audioDelayMs = desiredAudioDelayMs
                )
                startNativeAudioPlayer(uri)
                return
            }

            if (usingCodecFallback) {
                syncCodecFallback(targetPosMs, isPlaying, linkedSession, forceSeek = delayChanged)
            } else {
                if (trackChanged) {
                    selectAudioTrackOnNativePlayer(desiredAudioTrackIndex)
                }
                syncNativePlayer(isPlaying, linkedSession, forceSeek = delayChanged)
            }
        }
    }

    private fun computeAlignedTargetMs(nowMono: Long = SystemClock.elapsedRealtime()): Long {
        val elapsedSinceArrival = if (desiredPlaying && anchorArrivalMonoMs > 0L) {
            ((nowMono - anchorArrivalMonoMs) * desiredSpeed).toLong().coerceIn(0L, 4000L)
        } else 0L
        val baseLag = if (applyPcLagFlag) DEFAULT_PC_DISPLAY_LAG_MS else 0L
        return (anchorRemotePosMs + elapsedSinceArrival - baseLag - desiredAudioDelayMs).coerceAtLeast(0L)
    }

    private fun startNativeAudioPlayer(uri: Uri) {
        mainHandler.post {
            synchronized(lifecycleLock) {
                if (currentUri != uri) return@post
                releaseMediaPlayerOnly()
                playerPrepared = false
                seekInProgress.set(false)
                val mp = MediaPlayer()
                mediaPlayer = mp
                try {
                    mp.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build()
                    )
                    mp.setDataSource(context, uri)
                    mp.setOnSeekCompleteListener { completedMp ->
                        synchronized(lifecycleLock) {
                            if (mediaPlayer === completedMp && playerPrepared) {
                                seekInProgress.set(false)
                                if (desiredPlaying && !completedMp.isPlaying) {
                                    runCatching { completedMp.start() }
                                }
                            }
                        }
                    }
                    mp.setOnPreparedListener { preparedMp ->
                        synchronized(lifecycleLock) {
                            if (mediaPlayer === preparedMp) {
                                playerPrepared = true
                                preparedMp.setVolume(volume, volume)
                                selectAudioTrackInternal(preparedMp, desiredAudioTrackIndex)
                                if (desiredSpeed != 1.0f) {
                                    runCatching {
                                        preparedMp.playbackParams = preparedMp.playbackParams.setSpeed(desiredSpeed)
                                    }
                                }
                                // Compute the fresh target RIGHT NOW after prepareAsync latency
                                val startMs = computeAlignedTargetMs()
                                if (startMs > 0) {
                                    seekInProgress.set(true)
                                    runCatching {
                                        preparedMp.seekTo(startMs, MediaPlayer.SEEK_CLOSEST)
                                    }.onFailure {
                                        seekInProgress.set(false)
                                        runCatching { preparedMp.seekTo(startMs.toInt()) }
                                        if (desiredPlaying) runCatching { preparedMp.start() }
                                    }
                                } else if (desiredPlaying) {
                                    runCatching { preparedMp.start() }
                                }
                                _state.value = _state.value.copy(
                                    active = true,
                                    isPlaying = desiredPlaying,
                                    positionMs = startMs,
                                    driftMs = 0L,
                                    audioTrackIndex = desiredAudioTrackIndex,
                                    audioDelayMs = desiredAudioDelayMs,
                                    error = null
                                )
                            }
                        }
                    }
                    mp.setOnErrorListener { _, _, _ ->
                        synchronized(lifecycleLock) {
                            releaseMediaPlayerOnly()
                            val activeUri = currentUri
                            if (activeUri != null) {
                                usingCodecFallback = true
                                startCodecFallback(activeUri, computeAlignedTargetMs())
                            }
                        }
                        true
                    }
                    mp.setOnCompletionListener {
                        _state.value = _state.value.copy(isPlaying = false)
                    }
                    mp.prepareAsync()
                } catch (_: Exception) {
                    releaseMediaPlayerOnly()
                    usingCodecFallback = true
                    startCodecFallback(uri, computeAlignedTargetMs())
                }
            }
        }
    }

    private fun selectAudioTrackOnNativePlayer(audioOrderIdx: Int) {
        mainHandler.post {
            synchronized(lifecycleLock) {
                val mp = mediaPlayer ?: return@post
                if (!playerPrepared) return@post
                selectAudioTrackInternal(mp, audioOrderIdx)
            }
        }
    }

    private fun selectAudioTrackInternal(mp: MediaPlayer, audioOrderIdx: Int) {
        runCatching {
            val tracks = mp.trackInfo
            val audioIndices = mutableListOf<Int>()
            for (i in tracks.indices) {
                if (tracks[i].trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                    audioIndices += i
                }
            }
            val targetMpIndex = audioIndices.getOrNull(audioOrderIdx) ?: return@runCatching
            mp.selectTrack(targetMpIndex)
        }
    }

    private fun syncNativePlayer(
        isPlaying: Boolean,
        linkedSession: String?,
        forceSeek: Boolean = false
    ) {
        if (mediaPlayer == null || !playerPrepared) return

        mainHandler.post {
            synchronized(lifecycleLock) {
                val activeMp = mediaPlayer ?: return@post
                if (!playerPrepared) return@post

                val currentlyPlaying = runCatching { activeMp.isPlaying }.getOrDefault(false)
                if (isPlaying && !currentlyPlaying && !seekInProgress.get()) {
                    runCatching { activeMp.start() }
                } else if (!isPlaying && currentlyPlaying) {
                    runCatching { activeMp.pause() }
                }

                if (seekInProgress.get() && !forceSeek) return@post

                val targetPosMs = computeAlignedTargetMs()
                val currentPosMs = runCatching { activeMp.currentPosition.toLong() }.getOrDefault(targetPosMs)
                val driftMs = targetPosMs - currentPosMs
                val absDrift = abs(driftMs)

                val shouldSeek = if (forceSeek || absDrift >= HARD_RESYNC_DRIFT_MS) {
                    consecutiveDriftHits = 0
                    true
                } else if (absDrift >= FINE_RESYNC_DRIFT_MS) {
                    consecutiveDriftHits++
                    if (consecutiveDriftHits >= 2) {
                        consecutiveDriftHits = 0
                        true
                    } else false
                } else {
                    consecutiveDriftHits = 0
                    false
                }

                if (shouldSeek) {
                    seekInProgress.set(true)
                    val freshTarget = computeAlignedTargetMs()
                    runCatching {
                        activeMp.seekTo(freshTarget, MediaPlayer.SEEK_CLOSEST)
                    }.onFailure {
                        seekInProgress.set(false)
                        runCatching { activeMp.seekTo(freshTarget.toInt()) }
                    }
                }

                _state.value = _state.value.copy(
                    active = true,
                    linkedSessionId = linkedSession,
                    isPlaying = isPlaying,
                    positionMs = currentPosMs,
                    driftMs = driftMs,
                    audioTrackIndex = desiredAudioTrackIndex,
                    audioDelayMs = desiredAudioDelayMs
                )
            }
        }
    }

    fun setVolume(vol: Float) {
        volume = vol.coerceIn(0f, 1f)
        mainHandler.post {
            runCatching { mediaPlayer?.setVolume(volume, volume) }
        }
        runCatching { codecAudioTrackRef?.setVolume(volume) }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            stopInternal()
            currentMediaId = null
            currentUri = null
            linkedSessionId = null
            desiredPlaying = false
            _state.value = AudioSyncState(active = false)
        }
    }

    private fun stopInternal() {
        releaseMediaPlayerOnly()
        stopCodecFallback()
    }

    private fun releaseMediaPlayerOnly() {
        playerPrepared = false
        seekInProgress.set(false)
        val mp = mediaPlayer
        mediaPlayer = null
        if (mp != null) {
            runCatching {
                if (mp.isPlaying) mp.stop()
                mp.release()
            }
        }
    }

    // --- MediaCodec + AudioTrack Fallback ---

    private fun startCodecFallback(uri: Uri, startPosMs: Long) {
        stopCodecFallback()
        codecLastPositionUs = startPosMs * 1000L
        codecSeekTargetUs.set(startPosMs * 1000L)
        codecRunning.set(true)
        codecWorkerThread = thread(start = true, name = "PocketStream-AudioCodec") {
            runCodecLoop(uri, desiredAudioTrackIndex)
        }
    }

    private fun syncCodecFallback(
        targetPosMs: Long,
        isPlaying: Boolean,
        linkedSession: String?,
        forceSeek: Boolean = false
    ) {
        runCatching {
            if (isPlaying) codecAudioTrackRef?.play() else codecAudioTrackRef?.pause()
        }
        val currentPosMs = codecLastPositionUs / 1000L
        val driftMs = targetPosMs - currentPosMs
        if (forceSeek || abs(driftMs) > HARD_RESYNC_DRIFT_MS) {
            codecSeekTargetUs.set(targetPosMs * 1000L)
        }
        _state.value = _state.value.copy(
            active = true,
            linkedSessionId = linkedSession,
            isPlaying = isPlaying,
            positionMs = currentPosMs,
            driftMs = driftMs,
            audioTrackIndex = desiredAudioTrackIndex,
            audioDelayMs = desiredAudioDelayMs
        )
    }

    private fun stopCodecFallback() {
        codecRunning.set(false)
        runCatching { codecAudioTrackRef?.pause() }
        runCatching { codecAudioTrackRef?.flush() }
        codecWorkerThread?.join(500)
        codecWorkerThread = null
    }

    private fun buildAudioTrackForFormat(fmt: MediaFormat): AudioTrack {
        val sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channelCount = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val channelMask = when (channelCount) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            4 -> AudioFormat.CHANNEL_OUT_QUAD
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
            else -> AudioFormat.CHANNEL_OUT_STEREO
        }
        val pcmEncoding = if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, pcmEncoding)
            .coerceAtLeast(16 * 1024)

        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(pcmEncoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 4)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .apply {
                setVolume(volume)
                if (desiredPlaying) play()
            }
    }

    private fun runCodecLoop(uri: Uri, audioOrderIndex: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var audioTrack: AudioTrack? = null

        try {
            extractor.setDataSource(context, uri, null)
            val audioTracks = mutableListOf<Pair<Int, MediaFormat>>()
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTracks += i to fmt
                }
            }
            if (audioTracks.isEmpty()) {
                _state.value = _state.value.copy(active = false, error = "No audio track found")
                return
            }
            val chosen = audioTracks.getOrElse(audioOrderIndex.coerceAtLeast(0)) { audioTracks.first() }
            extractor.selectTrack(chosen.first)
            val inputFormat = chosen.second
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)!!
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inputFormat, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false

            while (codecRunning.get() && !sawOutputEos) {
                val pendingSeek = codecSeekTargetUs.getAndSet(-1L)
                if (pendingSeek >= 0L) {
                    extractor.seekTo(pendingSeek, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    codec.flush()
                    audioTrack?.pause()
                    audioTrack?.flush()
                    if (desiredPlaying) audioTrack?.play()
                    sawInputEos = false
                    codecLastPositionUs = pendingSeek
                }

                if (!desiredPlaying) {
                    Thread.sleep(35)
                    continue
                }

                if (!sawInputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf: ByteBuffer = codec.getInputBuffer(inIdx) ?: continue
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val realFormat = codec.outputFormat
                    runCatching {
                        audioTrack?.pause()
                        audioTrack?.flush()
                        audioTrack?.release()
                    }
                    audioTrack = buildAudioTrackForFormat(realFormat)
                    codecAudioTrackRef = audioTrack
                } else if (outIdx >= 0) {
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size > 0) {
                        if (audioTrack == null) {
                            audioTrack = buildAudioTrackForFormat(codec.outputFormat)
                            codecAudioTrackRef = audioTrack
                        }
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            audioTrack.write(outBuf, bufferInfo.size, AudioTrack.WRITE_BLOCKING)
                            codecLastPositionUs = bufferInfo.presentationTimeUs
                            _state.value = _state.value.copy(positionMs = codecLastPositionUs / 1000L)
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        sawOutputEos = true
                    }
                }
            }
        } catch (e: Exception) {
            _state.value = _state.value.copy(
                active = false,
                error = "Audio sync error: ${e.message ?: "decoder failed"}"
            )
        } finally {
            codecAudioTrackRef = null
            runCatching {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.release()
            }
            runCatching {
                codec?.stop()
                codec?.release()
            }
            runCatching { extractor.release() }
            codecRunning.set(false)
        }
    }
}
