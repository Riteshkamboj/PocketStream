package com.pocketstream.app.playback

import android.content.Context
import android.media.*
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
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
    val error: String? = null
)

/**
 * Plays ONLY the audio track of a local media URI synchronized to a remote session's clock.
 *
 * Uses Android's native MediaPlayer without a video Surface (identical audio fidelity, HE-AAC/5.1
 * downmixing, and gapless buffering as local video playback) with SEEK_CLOSEST sync and zero
 * software WSOLA pitch/time-stretch distortion. Falls back to MediaExtractor + MediaCodec +
 * AudioTrack (handling INFO_OUTPUT_FORMAT_CHANGED and PCM_FLOAT) if MediaPlayer rejects a container.
 */
class AndroidAudioSyncEngine(private val context: Context) {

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
    private var pendingStartPositionMs: Long = 0L

    // Primary native MediaPlayer (no Surface = audio pipeline only, crystal clear)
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
        clockOffsetMs: Long
    ) {
        val nowMs = System.currentTimeMillis()
        val elapsedSinceStamp = if (isPlaying && remoteTimestampMs > 0) {
            ((nowMs + clockOffsetMs) - remoteTimestampMs).coerceIn(0L, 1500L)
        } else 0L
        val targetPosMs = (remotePositionMs + (elapsedSinceStamp * remoteSpeed).toLong()).coerceAtLeast(0L)

        synchronized(lifecycleLock) {
            linkedSessionId = linkedSession
            currentTitle = title
            desiredPlaying = isPlaying
            desiredSpeed = remoteSpeed.coerceIn(0.5f, 2.0f)

            val needReload = currentMediaId != mediaId ||
                (!usingCodecFallback && mediaPlayer == null) ||
                (usingCodecFallback && !codecRunning.get())

            if (needReload) {
                stopInternal()
                currentMediaId = mediaId
                val uri = Uri.parse(uriString)
                currentUri = uri
                pendingStartPositionMs = targetPosMs
                usingCodecFallback = false
                _state.value = AudioSyncState(
                    active = true,
                    mediaId = mediaId,
                    mediaTitle = title,
                    linkedSessionId = linkedSession,
                    isPlaying = isPlaying,
                    positionMs = targetPosMs
                )
                startNativeAudioPlayer(uri)
                return
            }

            if (usingCodecFallback) {
                syncCodecFallback(targetPosMs, isPlaying, linkedSession)
            } else {
                syncNativePlayer(targetPosMs, isPlaying, linkedSession)
            }
        }
    }

    private fun startNativeAudioPlayer(uri: Uri) {
        mainHandler.post {
            synchronized(lifecycleLock) {
                if (currentUri != uri) return@post
                releaseMediaPlayerOnly()
                playerPrepared = false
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
                    mp.setOnPreparedListener { preparedMp ->
                        synchronized(lifecycleLock) {
                            if (mediaPlayer === preparedMp) {
                                playerPrepared = true
                                preparedMp.setVolume(volume, volume)
                                val startMs = pendingStartPositionMs
                                if (startMs > 0) {
                                    runCatching {
                                        preparedMp.seekTo(startMs, MediaPlayer.SEEK_CLOSEST)
                                    }.onFailure {
                                        runCatching { preparedMp.seekTo(startMs.toInt()) }
                                    }
                                }
                                if (desiredSpeed != 1.0f) {
                                    runCatching {
                                        preparedMp.playbackParams = preparedMp.playbackParams.setSpeed(desiredSpeed)
                                    }
                                }
                                if (desiredPlaying) {
                                    preparedMp.start()
                                }
                                _state.value = _state.value.copy(
                                    active = true,
                                    isPlaying = desiredPlaying,
                                    positionMs = startMs,
                                    driftMs = 0L,
                                    error = null
                                )
                            }
                        }
                    }
                    mp.setOnErrorListener { _, _, _ ->
                        // Fallback to MediaExtractor + MediaCodec if MediaPlayer fails on a container
                        synchronized(lifecycleLock) {
                            releaseMediaPlayerOnly()
                            val activeUri = currentUri
                            if (activeUri != null) {
                                usingCodecFallback = true
                                startCodecFallback(activeUri, pendingStartPositionMs)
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
                    startCodecFallback(uri, pendingStartPositionMs)
                }
            }
        }
    }

    private fun syncNativePlayer(targetPosMs: Long, isPlaying: Boolean, linkedSession: String?) {
        pendingStartPositionMs = targetPosMs
        if (mediaPlayer == null || !playerPrepared) return

        mainHandler.post {
            synchronized(lifecycleLock) {
                val activeMp = mediaPlayer ?: return@post
                if (!playerPrepared) return@post

                val currentlyPlaying = runCatching { activeMp.isPlaying }.getOrDefault(false)
                if (isPlaying && !currentlyPlaying) {
                    runCatching { activeMp.start() }
                } else if (!isPlaying && currentlyPlaying) {
                    runCatching { activeMp.pause() }
                }

                val currentPosMs = runCatching { activeMp.currentPosition.toLong() }.getOrDefault(targetPosMs)
                val driftMs = targetPosMs - currentPosMs
                // Keep speed clean at 1.0x (never warp audio); only seek on genuine scrub/drift > 400ms
                if (abs(driftMs) > 400L) {
                    runCatching {
                        activeMp.seekTo(targetPosMs, MediaPlayer.SEEK_CLOSEST)
                    }.onFailure {
                        runCatching { activeMp.seekTo(targetPosMs.toInt()) }
                    }
                }

                _state.value = _state.value.copy(
                    active = true,
                    linkedSessionId = linkedSession,
                    isPlaying = isPlaying,
                    positionMs = currentPosMs,
                    driftMs = driftMs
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
        val mp = mediaPlayer
        mediaPlayer = null
        if (mp != null) {
            runCatching {
                if (mp.isPlaying) mp.stop()
                mp.release()
            }
        }
    }

    // --- Fixed MediaCodec + AudioTrack Fallback (handles INFO_OUTPUT_FORMAT_CHANGED & PCM_FLOAT) ---

    private fun startCodecFallback(uri: Uri, startPosMs: Long) {
        stopCodecFallback()
        codecLastPositionUs = startPosMs * 1000L
        codecSeekTargetUs.set(startPosMs * 1000L)
        codecRunning.set(true)
        codecWorkerThread = thread(start = true, name = "PocketStream-AudioCodec") {
            runCodecLoop(uri)
        }
    }

    private fun syncCodecFallback(targetPosMs: Long, isPlaying: Boolean, linkedSession: String?) {
        runCatching {
            if (isPlaying) codecAudioTrackRef?.play() else codecAudioTrackRef?.pause()
        }
        val currentPosMs = codecLastPositionUs / 1000L
        val driftMs = targetPosMs - currentPosMs
        if (abs(driftMs) > 400L) {
            codecSeekTargetUs.set(targetPosMs * 1000L)
        }
        _state.value = _state.value.copy(
            active = true,
            linkedSessionId = linkedSession,
            isPlaying = isPlaying,
            positionMs = currentPosMs,
            driftMs = driftMs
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

    private fun runCodecLoop(uri: Uri) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var audioTrack: AudioTrack? = null

        try {
            extractor.setDataSource(context, uri, null)
            var audioTrackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    inputFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || inputFormat == null) {
                _state.value = _state.value.copy(active = false, error = "No audio track found")
                return
            }

            extractor.selectTrack(audioTrackIndex)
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
