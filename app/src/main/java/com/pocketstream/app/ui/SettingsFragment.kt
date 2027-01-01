package com.pocketstream.app.ui

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.switchmaterial.SwitchMaterial
import com.pocketstream.app.PocketStreamApp
import com.pocketstream.app.R
import com.pocketstream.app.scanner.CodecCapabilityDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsFragment : Fragment() {

    private lateinit var app: PocketStreamApp
    private lateinit var foldersContainer: LinearLayout
    private lateinit var tvPinDisplay: TextView
    private lateinit var switchRequirePin: SwitchMaterial
    private lateinit var etServerPort: EditText
    private lateinit var etMaxStreams: EditText
    private lateinit var tvConnectedDevices: TextView
    private lateinit var tvStorageStats: TextView

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_settings, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        app = requireActivity().application as PocketStreamApp

        foldersContainer = view.findViewById(R.id.foldersListContainer)
        tvPinDisplay = view.findViewById(R.id.tvPinDisplay)
        switchRequirePin = view.findViewById(R.id.switchRequirePin)
        etServerPort = view.findViewById(R.id.etServerPort)
        etMaxStreams = view.findViewById(R.id.etMaxStreams)
        tvConnectedDevices = view.findViewById(R.id.tvConnectedDevicesSummary)
        tvStorageStats = view.findViewById(R.id.tvStorageStats)

        view.findViewById<Button>(R.id.btnAddFolder).setOnClickListener {
            (activity as? MainActivity)?.launchFolderPicker()
        }
        view.findViewById<Button>(R.id.btnRescanLibrary).setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val res = app.mediaScanner.scanAllFolders(forceFullRescan = true)
                val msg = if (res.errors.isEmpty()) {
                    "Scanned ${res.filesScanned} media files."
                } else {
                    "Scanned ${res.filesScanned} files (${res.errors.size} warnings): ${res.errors.first()}"
                }
                Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
            }
        }

        val btnSettingsServerToggle = view.findViewById<Button>(R.id.btnSettingsServerToggle)
        btnSettingsServerToggle.setOnClickListener {
            (activity as? MainActivity)?.toggleServer()
        }
        viewLifecycleOwner.lifecycleScope.launch {
            com.pocketstream.app.server.StreamingForegroundService.status.collect { st ->
                if (isAdded) {
                    btnSettingsServerToggle.text = if (st.running) "Stop Server" else "Start Server"
                }
            }
        }

        view.findViewById<Button>(R.id.btnRegenPin).setOnClickListener {
            val newPin = app.securityManager.regeneratePin()
            val cur = app.repository.getSettings()
            app.repository.saveSettings(cur.copy(accessPin = newPin))
            tvPinDisplay.text = "Access PIN: $newPin"
            com.pocketstream.app.server.StreamingForegroundService.refreshIps(app)
        }

        view.findViewById<Button>(R.id.btnSaveServerSettings).setOnClickListener {
            val port = etServerPort.text.toString().toIntOrNull()?.coerceIn(1024, 65535) ?: 8080
            val maxStreams = etMaxStreams.text.toString().toIntOrNull()?.coerceIn(1, 12) ?: 4
            val reqPin = switchRequirePin.isChecked
            val cur = app.repository.getSettings()
            app.securityManager.requirePin = reqPin
            app.httpServer.maxSimultaneousStreams = maxStreams
            app.repository.saveSettings(
                cur.copy(
                    serverPort = port,
                    requirePin = reqPin,
                    maxSimultaneousStreams = maxStreams
                )
            )
            com.pocketstream.app.server.StreamingForegroundService.refreshIps(app)
            Toast.makeText(requireContext(), "Settings saved", Toast.LENGTH_SHORT).show()
        }

        view.findViewById<Button>(R.id.btnClearThumbCache).setOnClickListener {
            app.thumbnailManager.clearCache()
            refreshStats()
            Toast.makeText(requireContext(), "Thumbnail cache cleared", Toast.LENGTH_SHORT).show()
        }

        view.findViewById<Button>(R.id.btnBatteryOpt).setOnClickListener {
            requestBatteryExemption()
        }

        view.findViewById<Button>(R.id.btnViewCodecs).setOnClickListener {
            val list = CodecCapabilityDetector.summaryList().joinToString("\n")
            AlertDialog.Builder(requireContext())
                .setTitle("Hardware & System Decoders")
                .setMessage(list.ifBlank { "No decoders detected" })
                .setPositiveButton("OK", null)
                .show()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            app.repository.libraryVersion.collect {
                if (isAdded) refreshAll()
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            app.sessionManager.sessionList.collect { list ->
                if (!isAdded) return@collect
                val remote = list.filter { it.sessionId != com.pocketstream.app.playback.SessionManager.LOCAL_PHONE_SESSION_ID }
                tvConnectedDevices.text = if (remote.isEmpty()) {
                    "No external browsers connected yet."
                } else {
                    remote.joinToString("\n") { d ->
                        "• ${d.deviceName} (${d.clientIp}) — ${d.mediaTitle ?: "Idle"} [${d.outputMode.label}]"
                    }
                }
            }
        }
    }

    private fun refreshAll() {
        val settings = app.repository.getSettings()
        tvPinDisplay.text = "Access PIN: ${app.securityManager.currentPin}"
        switchRequirePin.isChecked = settings.requirePin
        etServerPort.setText(settings.serverPort.toString())
        etMaxStreams.setText(settings.maxSimultaneousStreams.toString())

        renderFolders()
        refreshStats()
    }

    private fun renderFolders() {
        foldersContainer.removeAllViews()
        val folders = app.repository.getFolders()
        if (folders.isEmpty()) {
            val tv = TextView(requireContext()).apply {
                text = "No folders selected."
                setTextColor(resources.getColor(R.color.ps_text_secondary, null))
            }
            foldersContainer.addView(tv)
            return
        }
        for (f in folders) {
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(12, 10, 12, 10)
                setBackgroundColor(resources.getColor(R.color.ps_surface_card, null))
            }
            val label = TextView(requireContext()).apply {
                text = f.displayName + if (!f.accessible) " (Permission Revoked)" else ""
                setTextColor(resources.getColor(R.color.ps_text_primary, null))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val removeBtn = Button(requireContext()).apply {
                text = "Remove"
                setOnClickListener {
                    runCatching {
                        requireContext().contentResolver.releasePersistableUriPermission(
                            Uri.parse(f.treeUri),
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    }
                    app.repository.removeFolder(f.treeUri)
                }
            }
            row.addView(label)
            row.addView(removeBtn)
            foldersContainer.addView(row)
        }
    }

    private fun refreshStats() {
        viewLifecycleOwner.lifecycleScope.launch {
            val (count, dups, bytes) = withContext(Dispatchers.IO) { app.repository.getLibraryStats() }
            val thumbBytes = withContext(Dispatchers.IO) { app.thumbnailManager.getDiskCacheSizeBytes() }
            if (!isAdded) return@launch
            tvStorageStats.text =
                "Library items: $count ($dups duplicate(s) hidden)\n" +
                "Total media size: ${MediaDialogs.formatBytes(bytes)}\n" +
                "Thumbnail cache: ${MediaDialogs.formatBytes(thumbBytes)} / ${app.repository.getSettings().thumbnailCacheMaxMb} MB"
        }
    }

    private fun requestBatteryExemption() {
        val pm = requireContext().getSystemService(PowerManager::class.java)
        val pkg = requireContext().packageName
        if (pm.isIgnoringBatteryOptimizations(pkg)) {
            Toast.makeText(requireContext(), "Battery optimization already disabled for PocketStream", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:$pkg"))
        runCatching { startActivity(intent) }.onFailure {
            Toast.makeText(requireContext(), "Open Android Settings > Battery to exempt PocketStream", Toast.LENGTH_LONG).show()
        }
    }
}
