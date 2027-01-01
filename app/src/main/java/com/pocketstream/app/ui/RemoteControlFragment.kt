package com.pocketstream.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.pocketstream.app.PocketStreamApp
import com.pocketstream.app.R
import com.pocketstream.app.model.AudioOutputTarget
import com.pocketstream.app.model.DeviceSession
import com.pocketstream.app.model.OutputMode
import com.pocketstream.app.playback.SessionManager
import kotlinx.coroutines.launch
import org.json.JSONObject

class RemoteControlFragment : Fragment() {

    private lateinit var app: PocketStreamApp
    private lateinit var audioSyncBanner: View
    private lateinit var tvAudioSyncTitle: TextView
    private lateinit var tvAudioSyncDetail: TextView
    private lateinit var btnStopHostAudio: Button
    private lateinit var spinnerDevices: Spinner
    private lateinit var tvNowPlaying: TextView
    private lateinit var tvPos: TextView
    private lateinit var tvDur: TextView
    private lateinit var seekTimeline: SeekBar
    private lateinit var seekVolume: SeekBar
    private lateinit var btnPlayPause: Button
    private lateinit var spinnerOutputMode: Spinner
    private lateinit var spinnerAudioTarget: Spinner
    private lateinit var spinnerSubtitle: Spinner

    private var sessions: List<DeviceSession> = emptyList()
    private var selectedSessionId: String? = null
    private var suppressSpinnerEvents = false
    private var seekingTimeline = false

    // Cache spinner keys so 1-second SYNC_TICK never resets open dropdowns
    private var lastDeviceAdapterKey: String = ""
    private var lastSubtitleMediaId: Long? = -999L

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_remote, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        app = requireActivity().application as PocketStreamApp

        audioSyncBanner = view.findViewById(R.id.audioSyncBanner)
        tvAudioSyncTitle = view.findViewById(R.id.tvAudioSyncTitle)
        tvAudioSyncDetail = view.findViewById(R.id.tvAudioSyncDetail)
        btnStopHostAudio = view.findViewById(R.id.btnStopHostAudio)
        spinnerDevices = view.findViewById(R.id.spinnerDevices)
        tvNowPlaying = view.findViewById(R.id.tvRemoteNowPlaying)
        tvPos = view.findViewById(R.id.tvRemotePos)
        tvDur = view.findViewById(R.id.tvRemoteDur)
        seekTimeline = view.findViewById(R.id.seekRemoteTimeline)
        seekVolume = view.findViewById(R.id.seekRemoteVolume)
        btnPlayPause = view.findViewById(R.id.btnRemotePlayPause)
        spinnerOutputMode = view.findViewById(R.id.spinnerRemoteOutputMode)
        spinnerAudioTarget = view.findViewById(R.id.spinnerRemoteAudioTarget)
        spinnerSubtitle = view.findViewById(R.id.spinnerRemoteSubtitle)

        setupStaticSpinners()
        bindControls(view)

        viewLifecycleOwner.lifecycleScope.launch {
            app.sessionManager.sessionList.collect { list ->
                if (!isAdded) return@collect
                // Only show Local Phone Player in the dropdown if it is playing something OR no remote device is connected
                val remote = list.filter { it.sessionId != SessionManager.LOCAL_PHONE_SESSION_ID }
                val local = list.firstOrNull { it.sessionId == SessionManager.LOCAL_PHONE_SESSION_ID }
                sessions = buildList {
                    addAll(remote)
                    if (local != null && (local.mediaId != null || remote.isEmpty())) {
                        add(local)
                    }
                }
                renderSessionList()
                renderSelectedSession()
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            app.audioSyncEngine.state.collect { st ->
                if (!isAdded) return@collect
                if (st.active) {
                    audioSyncBanner.visibility = View.VISIBLE
                    tvAudioSyncTitle.text = "Android Phone Playing Audio: ${st.mediaTitle}"
                    tvAudioSyncDetail.text = if (st.error != null) {
                        st.error
                    } else {
                        "Pos ${formatTime(st.positionMs)} • Drift ${st.driftMs} ms • ${if (st.isPlaying) "Playing" else "Paused"}"
                    }
                } else {
                    audioSyncBanner.visibility = View.GONE
                }
            }
        }
    }

    private fun setupStaticSpinners() {
        spinnerOutputMode.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            OutputMode.entries.map { it.label }
        )
        spinnerAudioTarget.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            listOf("PC / Browser Speaker", "Android Phone Speaker", "Muted")
        )

        spinnerDevices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressSpinnerEvents) return
                selectedSessionId = sessions.getOrNull(pos)?.sessionId
                lastSubtitleMediaId = -999L
                renderSelectedSession()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        spinnerOutputMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressSpinnerEvents) return
                val mode = OutputMode.entries[pos]
                sendCmd(JSONObject().put("action", "SET_OUTPUT_MODE").put("outputMode", mode.wireValue))
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        spinnerAudioTarget.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressSpinnerEvents) return
                val target = AudioOutputTarget.entries[pos]
                sendCmd(JSONObject().put("action", "SET_AUDIO_TARGET").put("audioOutputTarget", target.wireValue))
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        spinnerSubtitle.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressSpinnerEvents) return
                sendCmd(JSONObject().put("action", "SET_SUBTITLE").put("subtitleIndex", pos - 1))
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private fun bindControls(view: View) {
        btnStopHostAudio.setOnClickListener {
            val linked = app.audioSyncEngine.state.value.linkedSessionId
            if (linked != null) {
                app.sessionManager.sendCommand(
                    linked,
                    JSONObject().put("action", "SET_AUDIO_TARGET").put("audioOutputTarget", AudioOutputTarget.DEVICE.wireValue)
                )
            }
            app.audioSyncEngine.stop()
        }

        btnPlayPause.setOnClickListener {
            val cur = getSelectedSession() ?: return@setOnClickListener
            val action = if (cur.isPlaying) "PAUSE" else "PLAY"
            sendCmd(JSONObject().put("action", action))
        }
        view.findViewById<Button>(R.id.btnRemoteStop).setOnClickListener {
            sendCmd(JSONObject().put("action", "STOP"))
        }
        view.findViewById<Button>(R.id.btnRemotePrev).setOnClickListener {
            sendCmd(JSONObject().put("action", "PREV"))
        }
        view.findViewById<Button>(R.id.btnRemoteNext).setOnClickListener {
            sendCmd(JSONObject().put("action", "NEXT"))
        }
        view.findViewById<Button>(R.id.btnRemoteRew).setOnClickListener {
            sendCmd(JSONObject().put("action", "SEEK_DELTA").put("deltaMs", -10_000L))
        }
        view.findViewById<Button>(R.id.btnRemoteFwd).setOnClickListener {
            sendCmd(JSONObject().put("action", "SEEK_DELTA").put("deltaMs", 10_000L))
        }
        view.findViewById<Button>(R.id.btnRemoteFullscreen).setOnClickListener {
            sendCmd(JSONObject().put("action", "TOGGLE_FULLSCREEN"))
        }

        seekTimeline.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = getSelectedSession()?.durationMs ?: 0L
                    tvPos.text = formatTime((dur * progress) / 1000L)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { seekingTimeline = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                seekingTimeline = false
                val dur = getSelectedSession()?.durationMs ?: 0L
                if (dur > 0) {
                    val posMs = (dur * (sb?.progress ?: 0)) / 1000L
                    sendCmd(JSONObject().put("action", "SEEK").put("positionMs", posMs))
                }
            }
        })

        seekVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    sendCmd(JSONObject().put("action", "SET_VOLUME").put("volume", progress / 100.0))
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun renderSessionList() {
        val labels = sessions.map { s ->
            val stateTag = if (s.isPlaying) "Playing" else if (s.mediaId != null) "Paused" else "Idle"
            val hostTag = if (s.sessionId == SessionManager.LOCAL_PHONE_SESSION_ID) "" else " (${s.clientIp})"
            "${s.deviceName}$hostTag — $stateTag"
        }
        val newKey = sessions.joinToString("|") { "${it.sessionId}:${it.isPlaying}:${it.mediaId}" }
        if (newKey == lastDeviceAdapterKey) return
        lastDeviceAdapterKey = newKey

        suppressSpinnerEvents = true
        spinnerDevices.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            labels
        )
        val idx = sessions.indexOfFirst { it.sessionId == selectedSessionId }.let {
            if (it >= 0) it else sessions.indexOfFirst { s -> s.mediaId != null }.coerceAtLeast(0)
        }
        if (sessions.isNotEmpty()) {
            spinnerDevices.setSelection(idx)
            selectedSessionId = sessions[idx].sessionId
        } else {
            selectedSessionId = null
        }
        suppressSpinnerEvents = false
    }

    private fun renderSelectedSession() {
        val s = getSelectedSession()
        suppressSpinnerEvents = true
        if (s == null) {
            tvNowPlaying.text = "No active devices. Open PocketStream URL in a PC/tablet browser to connect."
            suppressSpinnerEvents = false
            return
        }
        val speakerName = when (s.audioOutputTarget) {
            AudioOutputTarget.DEVICE -> "PC / Browser"
            AudioOutputTarget.ANDROID_HOST -> "Android Phone"
            AudioOutputTarget.MUTED -> "Muted"
        }
        tvNowPlaying.text = if (s.mediaTitle != null) {
            "${s.mediaTitle}\n${s.outputMode.label} • Speaker: $speakerName"
        } else {
            "${s.deviceName} is connected and idle."
        }
        btnPlayPause.text = if (s.isPlaying) "Pause" else "Play"
        tvPos.text = formatTime(s.positionMs)
        tvDur.text = formatTime(s.durationMs)
        if (!seekingTimeline && s.durationMs > 0) {
            seekTimeline.progress = ((s.positionMs * 1000L) / s.durationMs).toInt().coerceIn(0, 1000)
        }
        seekVolume.progress = (s.volume * 100).toInt().coerceIn(0, 100)
        spinnerOutputMode.setSelection(OutputMode.entries.indexOf(s.outputMode).coerceAtLeast(0))
        spinnerAudioTarget.setSelection(AudioOutputTarget.entries.indexOf(s.audioOutputTarget).coerceAtLeast(0))

        if (lastSubtitleMediaId != s.mediaId) {
            lastSubtitleMediaId = s.mediaId
            val subLabels = mutableListOf("Off")
            if (s.mediaId != null) {
                subLabels.addAll(app.repository.getSubtitlesForMedia(s.mediaId).map { it.displayName })
            }
            spinnerSubtitle.adapter = ArrayAdapter(
                requireContext(),
                android.R.layout.simple_spinner_dropdown_item,
                subLabels
            )
        }
        val subCount = spinnerSubtitle.adapter?.count ?: 1
        val subSel = (s.subtitleIndex + 1).coerceIn(0, (subCount - 1).coerceAtLeast(0))
        spinnerSubtitle.setSelection(subSel)
        suppressSpinnerEvents = false
    }

    private fun getSelectedSession(): DeviceSession? =
        sessions.firstOrNull { it.sessionId == selectedSessionId }

    private fun sendCmd(cmd: JSONObject) {
        val sid = selectedSessionId ?: return
        val ok = app.sessionManager.sendCommand(sid, cmd)
        if (!ok) {
            Toast.makeText(requireContext(), "Device WebSocket disconnected", Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatTime(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}
