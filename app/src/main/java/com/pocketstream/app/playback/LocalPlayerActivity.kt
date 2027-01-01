package com.pocketstream.app.playback

import android.app.AlertDialog
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.pocketstream.app.PocketStreamApp
import com.pocketstream.app.R
import com.pocketstream.app.model.AudioOutputTarget
import com.pocketstream.app.model.AudioTrackInfo
import com.pocketstream.app.model.MediaItem
import com.pocketstream.app.model.OutputMode
import com.pocketstream.app.model.SubtitleTrack
import com.pocketstream.app.scanner.MediaTrackInspector
import com.pocketstream.app.scanner.SubtitleConverter
import com.pocketstream.app.scanner.SubtitleCue
import org.json.JSONObject
import java.nio.charset.StandardCharsets

/**
 * Fullscreen local Android player supporting Video+Audio, Video-Only, Audio-Only (via
 * AndroidAudioSyncEngine without video decoding), Disabled mode, multi-audio track switching,
 * local/embedded subtitles (.srt/.vtt/.ass/.ssa), and Remote Control commands from SessionManager.
 */
class LocalPlayerActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_MEDIA_ID = "extra_media_id"
    }

    private lateinit var app: PocketStreamApp
    private lateinit var surfaceView: SurfaceView
    private lateinit var tvTitle: TextView
    private lateinit var tvPos: TextView
    private lateinit var tvDur: TextView
    private lateinit var tvSubtitleOverlay: TextView
    private lateinit var tvAudioOnlyNotice: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnPlayPause: Button
    private lateinit var btnOutputMode: Button
    private lateinit var btnAudioTrack: Button
    private lateinit var btnSubs: Button
    private lateinit var btnPrev: Button
    private lateinit var btnNext: Button
    private lateinit var playerHud: View

    private var mediaItem: MediaItem? = null
    private var mediaPlayer: MediaPlayer? = null
    private var surfaceReady = false
    private var outputMode = OutputMode.VIDEO_AUDIO
    private var audioTracks: List<AudioTrackInfo> = emptyList()
    private var selectedAudioTrackIdx = 0
    private var subtitleTracks: List<SubtitleTrack> = emptyList()
    private var activeCues: List<SubtitleCue> = emptyList()
    private var selectedSubIdx = -1
    private var currentVolume = 1.0f
    private var prevMediaId: Long? = null
    private var nextMediaId: Long? = null
    private var userSeeking = false
    private var isPrepared = false

    private val handler = Handler(Looper.getMainLooper())
    private val hideHudRunnable = Runnable {
        if (isCurrentlyPlaying() && !userSeeking && outputMode != OutputMode.AUDIO_ONLY) {
            playerHud.visibility = View.GONE
        }
    }
    private val tickRunnable = object : Runnable {
        override fun run() {
            updatePlaybackUi()
            handler.postDelayed(this, 400)
        }
    }

    private fun scheduleHudHide() {
        handler.removeCallbacks(hideHudRunnable)
        if (playerHud.visibility == View.VISIBLE && isCurrentlyPlaying()) {
            handler.postDelayed(hideHudRunnable, 3500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_local_player)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        app = application as PocketStreamApp
        bindViews()

        val mediaId = intent.getLongExtra(EXTRA_MEDIA_ID, -1L)
        if (mediaId <= 0) {
            finish()
            return
        }
        loadMedia(mediaId)

        app.sessionManager.localPlayerCommandListener = { cmd ->
            runOnUiThread { handleRemoteCommand(cmd) }
        }
    }

    private fun bindViews() {
        surfaceView = findViewById(R.id.surfaceView)
        tvTitle = findViewById(R.id.tvPlayerTitle)
        tvPos = findViewById(R.id.tvPlayerPos)
        tvDur = findViewById(R.id.tvPlayerDur)
        tvSubtitleOverlay = findViewById(R.id.tvSubtitleOverlay)
        tvAudioOnlyNotice = findViewById(R.id.tvAudioOnlyNotice)
        seekBar = findViewById(R.id.seekPlayer)
        btnPlayPause = findViewById(R.id.btnPlayerPlayPause)
        btnOutputMode = findViewById(R.id.btnPlayerOutputMode)
        btnAudioTrack = findViewById(R.id.btnPlayerAudioTrack)
        btnSubs = findViewById(R.id.btnPlayerSubs)
        btnPrev = findViewById(R.id.btnPlayerPrev)
        btnNext = findViewById(R.id.btnPlayerNext)
        playerHud = findViewById(R.id.playerHud)

        surfaceView.holder.addCallback(this)
        val toggleHud = View.OnClickListener {
            if (playerHud.visibility == View.VISIBLE) {
                playerHud.visibility = View.GONE
                handler.removeCallbacks(hideHudRunnable)
            } else {
                playerHud.visibility = View.VISIBLE
                scheduleHudHide()
            }
        }
        findViewById<View>(R.id.hudSpacer).setOnClickListener(toggleHud)
        surfaceView.setOnClickListener(toggleHud)

        findViewById<Button>(R.id.btnPlayerBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnPlayerRew).setOnClickListener { seekBy(-10_000L); scheduleHudHide() }
        findViewById<Button>(R.id.btnPlayerFwd).setOnClickListener { seekBy(10_000L); scheduleHudHide() }
        btnPlayPause.setOnClickListener { togglePlayPause(); scheduleHudHide() }
        btnOutputMode.setOnClickListener { cycleOutputMode(); scheduleHudHide() }
        btnAudioTrack.setOnClickListener { showAudioTrackPicker(); scheduleHudHide() }
        btnSubs.setOnClickListener { showSubtitlePicker(); scheduleHudHide() }
        btnPrev.setOnClickListener { prevMediaId?.let { loadMedia(it) } }
        btnNext.setOnClickListener { nextMediaId?.let { loadMedia(it) } }
        scheduleHudHide()

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = getDurationMs()
                    tvPos.text = formatTime((dur * progress) / 1000L)
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                userSeeking = false
                val dur = getDurationMs()
                if (dur > 0) {
                    seekTo((dur * (sb?.progress ?: 0)) / 1000L)
                }
            }
        })
    }

    private fun loadMedia(mediaId: Long) {
        saveCurrentProgress()
        releasePlayers()

        val item = app.repository.getMediaById(mediaId)
        if (item == null) {
            Toast.makeText(this, "Media file not found", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        mediaItem = item
        tvTitle.text = item.title
        selectedAudioTrackIdx = 0
        audioTracks = MediaTrackInspector.listAudioTracks(this, Uri.parse(item.uri))
        btnAudioTrack.visibility = if (audioTracks.size > 1) View.VISIBLE else View.GONE

        val dbSubs = app.repository.getSubtitlesForMedia(item.id).toMutableList()
        if (dbSubs.none { it.uri.startsWith("embedded://") }) {
            dbSubs += MediaTrackInspector.listEmbeddedSubtitles(this, item.id, Uri.parse(item.uri))
        }
        subtitleTracks = dbSubs
        activeCues = emptyList()
        selectedSubIdx = -1

        // Series Prev/Next
        prevMediaId = null
        nextMediaId = null
        if (item.seriesName != null) {
            val eps = app.repository.getTvSeriesGroups()
                .firstOrNull { it.seriesName == item.seriesName }
                ?.seasons?.values?.flatten().orEmpty()
            val idx = eps.indexOfFirst { it.id == item.id }
            if (idx >= 0) {
                prevMediaId = eps.getOrNull(idx - 1)?.id
                nextMediaId = eps.getOrNull(idx + 1)?.id
            }
        }
        btnPrev.visibility = if (prevMediaId != null) View.VISIBLE else View.GONE
        btnNext.visibility = if (nextMediaId != null) View.VISIBLE else View.GONE

        val resumeMs = app.repository.getPlaybackHistory(item.id, SessionManager.LOCAL_PHONE_SESSION_ID)
            ?.positionMs?.takeIf { it > 5000L } ?: 0L

        if (outputMode == OutputMode.AUDIO_ONLY) {
            startAudioOnly(item, resumeMs)
        } else if (surfaceReady && outputMode != OutputMode.DISABLED) {
            startVideoPlayer(item, resumeMs)
        }
        syncSessionState()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        val item = mediaItem ?: return
        if (mediaPlayer == null && outputMode != OutputMode.AUDIO_ONLY && outputMode != OutputMode.DISABLED) {
            val resumeMs = app.repository.getPlaybackHistory(item.id, SessionManager.LOCAL_PHONE_SESSION_ID)
                ?.positionMs?.takeIf { it > 5000L } ?: 0L
            startVideoPlayer(item, resumeMs)
        } else {
            runCatching { mediaPlayer?.setDisplay(holder) }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        runCatching { mediaPlayer?.setDisplay(null) }
    }

    private fun startVideoPlayer(item: MediaItem, startPosMs: Long) {
        releasePlayers()
        tvAudioOnlyNotice.visibility = View.GONE
        surfaceView.visibility = View.VISIBLE
        isPrepared = false

        val mp = MediaPlayer()
        mediaPlayer = mp
        try {
            mp.setDataSource(this, Uri.parse(item.uri))
            if (surfaceReady) mp.setDisplay(surfaceView.holder)
            mp.setOnPreparedListener { player ->
                isPrepared = true
                applyMuteAndVolume()
                if (startPosMs > 0 && startPosMs < player.duration) {
                    player.seekTo(startPosMs.toInt())
                }
                player.start()
                btnPlayPause.text = "Pause"
                (btnPlayPause as? com.google.android.material.button.MaterialButton)?.setIconResource(R.drawable.ic_pause)
                syncSessionState()
            }
            mp.setOnErrorListener { _, what, extra ->
                Toast.makeText(
                    this,
                    "Cannot play this video codec/container on device (code $what/$extra). Try streaming to a PC browser.",
                    Toast.LENGTH_LONG
                ).show()
                true
            }
            mp.setOnCompletionListener {
                btnPlayPause.text = "Play"
                saveCurrentProgress()
                syncSessionState()
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            Toast.makeText(this, "Playback error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun startAudioOnly(item: MediaItem, startPosMs: Long) {
        releaseVideoOnly()
        surfaceView.visibility = View.INVISIBLE
        tvAudioOnlyNotice.visibility = View.VISIBLE
        tvAudioOnlyNotice.text = "Audio-Only Mode\n${item.title}"
        app.audioSyncEngine.startOrSync(
            mediaId = item.id,
            uriString = item.uri,
            title = item.title,
            linkedSession = SessionManager.LOCAL_PHONE_SESSION_ID,
            remotePositionMs = startPosMs,
            remoteSpeed = 1.0f,
            isPlaying = true,
            remoteTimestampMs = System.currentTimeMillis(),
            clockOffsetMs = 0L
        )
        app.audioSyncEngine.setVolume(currentVolume)
        btnPlayPause.text = "Pause"
        syncSessionState()
    }

    private fun applyMuteAndVolume() {
        val vol = if (outputMode == OutputMode.VIDEO_ONLY) 0f else currentVolume
        runCatching { mediaPlayer?.setVolume(vol, vol) }
    }

    private fun cycleOutputMode() {
        val next = when (outputMode) {
            OutputMode.VIDEO_AUDIO -> OutputMode.VIDEO_ONLY
            OutputMode.VIDEO_ONLY -> OutputMode.AUDIO_ONLY
            OutputMode.AUDIO_ONLY -> OutputMode.DISABLED
            OutputMode.DISABLED -> OutputMode.VIDEO_AUDIO
        }
        setOutputMode(next)
    }

    private fun setOutputMode(mode: OutputMode) {
        val pos = getCurrentPositionMs()
        outputMode = mode
        btnOutputMode.text = "Mode: ${mode.label}"
        val item = mediaItem ?: return

        when (mode) {
            OutputMode.VIDEO_AUDIO, OutputMode.VIDEO_ONLY -> {
                app.audioSyncEngine.stop()
                if (mediaPlayer == null) {
                    startVideoPlayer(item, pos)
                } else {
                    tvAudioOnlyNotice.visibility = View.GONE
                    surfaceView.visibility = View.VISIBLE
                    applyMuteAndVolume()
                }
            }
            OutputMode.AUDIO_ONLY -> {
                startAudioOnly(item, pos)
            }
            OutputMode.DISABLED -> {
                releasePlayers()
                surfaceView.visibility = View.INVISIBLE
                tvAudioOnlyNotice.visibility = View.VISIBLE
                tvAudioOnlyNotice.text = "Playback Disabled"
                btnPlayPause.text = "Play"
            }
        }
        syncSessionState()
    }

    private fun togglePlayPause() {
        if (outputMode == OutputMode.DISABLED) return
        if (outputMode == OutputMode.AUDIO_ONLY) {
            val item = mediaItem ?: return
            val st = app.audioSyncEngine.state.value
            val nextPlay = !st.isPlaying
            app.audioSyncEngine.startOrSync(
                item.id, item.uri, item.title, SessionManager.LOCAL_PHONE_SESSION_ID,
                st.positionMs, 1.0f, nextPlay, System.currentTimeMillis(), 0L
            )
            btnPlayPause.text = if (nextPlay) "Pause" else "Play"
        } else {
            val mp = mediaPlayer ?: return
            if (!isPrepared) return
            if (mp.isPlaying) {
                mp.pause()
                btnPlayPause.text = "Play"
            } else {
                mp.start()
                btnPlayPause.text = "Pause"
                (btnPlayPause as? com.google.android.material.button.MaterialButton)?.setIconResource(R.drawable.ic_pause)
            }
        }
        syncSessionState()
    }

    private fun seekBy(deltaMs: Long) {
        seekTo((getCurrentPositionMs() + deltaMs).coerceAtLeast(0L))
    }

    private fun seekTo(posMs: Long) {
        val dur = getDurationMs()
        val target = if (dur > 0) posMs.coerceIn(0L, dur) else posMs.coerceAtLeast(0L)
        if (outputMode == OutputMode.AUDIO_ONLY) {
            val item = mediaItem ?: return
            val st = app.audioSyncEngine.state.value
            app.audioSyncEngine.startOrSync(
                item.id, item.uri, item.title, SessionManager.LOCAL_PHONE_SESSION_ID,
                target, 1.0f, st.isPlaying, System.currentTimeMillis(), 0L
            )
        } else if (isPrepared) {
            runCatching { mediaPlayer?.seekTo(target.toInt()) }
        }
        syncSessionState()
    }

    private fun showAudioTrackPicker() {
        val labels = if (audioTracks.isEmpty()) listOf("Default Audio") else audioTracks.map { it.label }
        AlertDialog.Builder(this)
            .setTitle("Audio Track")
            .setSingleChoiceItems(labels.toTypedArray(), selectedAudioTrackIdx.coerceIn(0, labels.lastIndex)) { dlg, which ->
                selectAudioTrack(which)
                dlg.dismiss()
            }
            .show()
    }

    private fun selectAudioTrack(audioOrderIdx: Int) {
        selectedAudioTrackIdx = audioOrderIdx.coerceAtLeast(0)
        val item = mediaItem ?: return
        if (outputMode == OutputMode.AUDIO_ONLY) {
            val st = app.audioSyncEngine.state.value
            app.audioSyncEngine.startOrSync(
                mediaId = item.id,
                uriString = item.uri,
                title = item.title,
                linkedSession = SessionManager.LOCAL_PHONE_SESSION_ID,
                remotePositionMs = st.positionMs,
                remoteSpeed = 1.0f,
                isPlaying = st.isPlaying,
                remoteTimestampMs = System.currentTimeMillis(),
                clockOffsetMs = 0L,
                audioTrackIndex = selectedAudioTrackIdx,
                applyPcDisplayLag = false
            )
            return
        }
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        runCatching {
            val tracks = mp.trackInfo
            val audioIndices = mutableListOf<Int>()
            for (i in tracks.indices) {
                if (tracks[i].trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                    audioIndices += i
                }
            }
            audioIndices.getOrNull(selectedAudioTrackIdx)?.let { mp.selectTrack(it) }
        }
    }

    private fun showSubtitlePicker() {
        val labels = mutableListOf("Off")
        labels.addAll(subtitleTracks.map { it.displayName })
        AlertDialog.Builder(this)
            .setTitle("Subtitles")
            .setSingleChoiceItems(labels.toTypedArray(), selectedSubIdx + 1) { dlg, which ->
                selectSubtitleTrack(which - 1)
                dlg.dismiss()
            }
            .show()
    }

    private fun selectSubtitleTrack(trackIdx: Int) {
        selectedSubIdx = trackIdx
        if (trackIdx < 0 || trackIdx >= subtitleTracks.size) {
            activeCues = emptyList()
            tvSubtitleOverlay.visibility = View.GONE
            return
        }
        val track = subtitleTracks[trackIdx]
        val item = mediaItem
        if (track.uri.startsWith("embedded://") && item != null) {
            val extIdx = track.uri.removePrefix("embedded://").toIntOrNull() ?: -1
            activeCues = MediaTrackInspector.extractEmbeddedSubtitleCues(
                this,
                Uri.parse(item.uri),
                extIdx,
                track.format
            )
        } else {
            val raw = runCatching {
                contentResolver.openInputStream(Uri.parse(track.uri))?.use {
                    it.bufferedReader(StandardCharsets.UTF_8).readText()
                }
            }.getOrNull() ?: ""
            activeCues = SubtitleConverter.parseCues(raw, track.format)
        }
    }

    private fun handleRemoteCommand(cmd: JSONObject) {
        when (cmd.optString("action")) {
            "PLAY" -> if (!isCurrentlyPlaying()) togglePlayPause()
            "PAUSE" -> if (isCurrentlyPlaying()) togglePlayPause()
            "STOP" -> finish()
            "SEEK" -> seekTo(cmd.optLong("positionMs", 0L))
            "SEEK_DELTA" -> seekBy(cmd.optLong("deltaMs", 0L))
            "SET_VOLUME" -> {
                currentVolume = cmd.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f)
                applyMuteAndVolume()
                app.audioSyncEngine.setVolume(currentVolume)
            }
            "SET_OUTPUT_MODE" -> setOutputMode(OutputMode.fromWire(cmd.optString("outputMode")))
            "SET_AUDIO_TRACK" -> selectAudioTrack(cmd.optInt("audioTrackIndex", 0))
            "SET_SUBTITLE" -> selectSubtitleTrack(cmd.optInt("subtitleIndex", -1))
            "NEXT" -> nextMediaId?.let { loadMedia(it) }
            "PREV" -> prevMediaId?.let { loadMedia(it) }
        }
    }

    private fun updatePlaybackUi() {
        val pos = getCurrentPositionMs()
        val dur = getDurationMs()
        tvPos.text = formatTime(pos)
        tvDur.text = formatTime(dur)
        if (!userSeeking && dur > 0) {
            seekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
        }

        if (activeCues.isNotEmpty()) {
            val cue = activeCues.firstOrNull { pos in it.startMs..it.endMs }
            if (cue != null) {
                tvSubtitleOverlay.text = cue.text
                tvSubtitleOverlay.visibility = View.VISIBLE
            } else {
                tvSubtitleOverlay.visibility = View.GONE
            }
        }
        syncSessionState()
    }

    private fun syncSessionState() {
        val item = mediaItem ?: return
        app.sessionManager.upsertSessionState(
            sessionId = SessionManager.LOCAL_PHONE_SESSION_ID,
            deviceName = "Android Phone (Local Player)",
            deviceType = "LocalPhone",
            clientIp = "127.0.0.1",
            mediaId = item.id,
            positionMs = getCurrentPositionMs(),
            durationMs = getDurationMs(),
            speed = 1.0f,
            isPlaying = isCurrentlyPlaying(),
            volume = currentVolume,
            outputMode = outputMode,
            audioOutputTarget = AudioOutputTarget.DEVICE,
            audioTrackIndex = selectedAudioTrackIdx,
            subtitleIndex = selectedSubIdx,
            isFullscreen = true
        )
    }

    private fun getCurrentPositionMs(): Long {
        return if (outputMode == OutputMode.AUDIO_ONLY) {
            app.audioSyncEngine.state.value.positionMs
        } else {
            if (isPrepared) runCatching { mediaPlayer?.currentPosition?.toLong() ?: 0L }.getOrDefault(0L) else 0L
        }
    }

    private fun getDurationMs(): Long {
        val itemDur = mediaItem?.durationMs ?: 0L
        if (outputMode == OutputMode.AUDIO_ONLY) return itemDur
        val mpDur = if (isPrepared) runCatching { mediaPlayer?.duration?.toLong() ?: 0L }.getOrDefault(0L) else 0L
        return if (mpDur > 0) mpDur else itemDur
    }

    private fun isCurrentlyPlaying(): Boolean {
        return if (outputMode == OutputMode.AUDIO_ONLY) {
            app.audioSyncEngine.state.value.isPlaying
        } else {
            isPrepared && runCatching { mediaPlayer?.isPlaying == true }.getOrDefault(false)
        }
    }

    private fun saveCurrentProgress() {
        val item = mediaItem ?: return
        val pos = getCurrentPositionMs()
        if (pos > 0) {
            app.repository.savePlaybackProgress(
                item.id,
                SessionManager.LOCAL_PHONE_SESSION_ID,
                pos,
                getDurationMs()
            )
        }
    }

    private fun releaseVideoOnly() {
        isPrepared = false
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
    }

    private fun releasePlayers() {
        releaseVideoOnly()
        app.audioSyncEngine.stop()
    }

    override fun onResume() {
        super.onResume()
        handler.post(tickRunnable)
    }

    override fun onPause() {
        handler.removeCallbacks(tickRunnable)
        saveCurrentProgress()
        super.onPause()
    }

    override fun onDestroy() {
        app.sessionManager.localPlayerCommandListener = null
        releasePlayers()
        super.onDestroy()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}
