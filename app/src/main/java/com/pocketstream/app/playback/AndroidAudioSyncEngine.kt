package com.pocketstream.app.playback

import android.content.Context
import android.media.*
import android.net.Uri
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
 * Plays ONLY the audio track of a local media URI via MediaExtractor -> MediaCodec -> AudioTrack.
 * Designed both for:
 * 1. Android acting as a synchronized wireless speaker for PC browser video playback (no video decode!).
 * 2. Local audio-only playback on the Android phone.
 */
class AndroidAudioSyncEngine(private val context: Context) {

    private val _state = MutableStateFlow(AudioSyncState())
    val state: StateFlow<AudioSyncState> = _state.asStateFlow()

    private val running = AtomicBoolean(false)
    private val playing = AtomicBoolean(false)
    private val seekTargetUs = AtomicLong(-1L)

    @Volatile
    private var currentMediaId: Long? = null

    @Volatile
    private var currentUri: Uri? = null

    @Volatile
    private var currentTitle: String = ""

    @Volatile
    private var linkedSessionId: String? = null

    @Volatile
    private var baseSpeed: Float = 1.0f

    @Volatile
    private var volume: Float = 1.0f

    @Volatile
    private var lastKnownAudioPositionUs: Long = 0L

    @Volatile
    private var audioTrackRef: AudioTrack? = null

    private var workerThread: Thread? = null
    private val lifecycleLock = Any()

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
        // Estimate where the remote clock is right now
        val elapsedSinceStamp = if (isPlaying && remoteTimestampMs > 0) {
            ((nowMs + clockOffsetMs) - remoteTimestampMs).coerceIn(0L, 2000L)
        } else 0L
        val targetPosMs = (remotePositionMs + (elapsedSinceStamp * remoteSpeed).toLong()).coerceAtLeast(0L)

        synchronized(lifecycleLock) {
            linkedSessionId = linkedSession
            currentTitle = title
            baseSpeed = remoteSpeed.coerceIn(0.5f, 2.0f)

            val needReload = currentMediaId != mediaId || !running.get()
            if (needReload) {
                stopInternal()
                currentMediaId = mediaId
                currentUri = Uri.parse(uriString)
                lastKnownAudioPositionUs = targetPosMs * 1000L
                seekTargetUs.set(targetPosMs * 1000L)
                playing.set(isPlaying)
                running.set(true)
                _state.value = AudioSyncState(
                    active = true,
                    mediaId = mediaId,
                    mediaTitle = title,
                    linkedSessionId = linkedSession,
                    isPlaying = isPlaying,
                    positionMs = targetPosMs
                )
                workerThread = thread(start = true, name = "PocketStream-AudioSync") {
                    runDecoderLoop(Uri.parse(uriString))
                }
                return
            }
        }

        // Already running same media: synchronize state & drift
        val wasPlaying = playing.getAndSet(isPlaying)
        if (wasPlaying != isPlaying) {
            runCatching {
                if (isPlaying) audioTrackRef?.play() else audioTrackRef?.pause()
            }
        }

        val currentPosMs = lastKnownAudioPositionUs / 1000L
        val driftMs = targetPosMs - currentPosMs
        if (abs(driftMs) > 250L) {
            seekTargetUs.set(targetPosMs * 1000L)
        } else if (isPlaying && abs(driftMs) > 25L) {
            // Smooth pitch-preserving micro-catchup without audible click
            val nudge = if (driftMs > 0) 1.03f else 0.97f
            applyPlaybackSpeed((baseSpeed * nudge).coerceIn(0.5f, 2.0f))
        } else {
            applyPlaybackSpeed(baseSpeed)
        }

        _state.value = _state.value.copy(
            active = true,
            linkedSessionId = linkedSession,
            isPlaying = isPlaying,
            positionMs = currentPosMs,
            driftMs = driftMs
        )
    }

    fun setVolume(vol: Float) {
        volume = vol.coerceIn(0f, 1f)
        runCatching { audioTrackRef?.setVolume(volume) }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            stopInternal()
            currentMediaId = null
            currentUri = null
            linkedSessionId = null
            _state.value = AudioSyncState(active = false)
        }
    }

    private fun stopInternal() {
        running.set(false)
        playing.set(false)
        runCatching { audioTrackRef?.pause() }
        runCatching { audioTrackRef?.flush() }
        workerThread?.join(500)
        workerThread = null
    }

    private fun applyPlaybackSpeed(speed: Float) {
        val track = audioTrackRef ?: return
        runCatching {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                val params = track.playbackParams
                params.speed = speed
                track.playbackParams = params
            }
        }
    }

    private fun runDecoderLoop(uri: Uri) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var audioTrack: AudioTrack? = null

        try {
            extractor.setDataSource(context, uri, null)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) {
                _state.value = _state.value.copy(active = false, error = "No audio track found in media")
                return
            }

            extractor.selectTrack(audioTrackIndex)
            val mime = audioFormat.getString(MediaFormat.KEY_MIME)!!
            val sampleRate = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channelCount = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val channelMask = when (channelCount) {
                1 -> AudioFormat.CHANNEL_OUT_MONO
                2 -> AudioFormat.CHANNEL_OUT_STEREO
                6 -> AudioFormat.CHANNEL_OUT_5POINT1
                else -> AudioFormat.CHANNEL_OUT_STEREO
            }
            val pcmEncoding = if (audioFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                audioFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, pcmEncoding)
                .coerceAtLeast(16 * 1024)

            audioTrack = AudioTrack.Builder()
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
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            audioTrack.setVolume(volume)
            audioTrackRef = audioTrack
            if (playing.get()) {
                audioTrack.play()
                applyPlaybackSpeed(baseSpeed)
            }

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false

            while (running.get() && !sawOutputEos) {
                // Handle seek requests immediately
                val pendingSeek = seekTargetUs.getAndSet(-1L)
                if (pendingSeek >= 0L) {
                    extractor.seekTo(pendingSeek, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    codec.flush()
                    audioTrack.pause()
                    audioTrack.flush()
                    if (playing.get()) {
                        audioTrack.play()
                        applyPlaybackSpeed(baseSpeed)
                    }
                    sawInputEos = false
                    lastKnownAudioPositionUs = pendingSeek
                }

                if (!playing.get()) {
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
                            val pts = extractor.sampleTime
                            codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && bufferInfo.size > 0) {
                        val pcmBytes = ByteArray(bufferInfo.size)
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        outBuf.get(pcmBytes)
                        audioTrack.write(pcmBytes, 0, pcmBytes.size)
                        lastKnownAudioPositionUs = bufferInfo.presentationTimeUs
                        _state.value = _state.value.copy(positionMs = lastKnownAudioPositionUs / 1000L)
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
            audioTrackRef = null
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
            running.set(false)
        }
    }
}
