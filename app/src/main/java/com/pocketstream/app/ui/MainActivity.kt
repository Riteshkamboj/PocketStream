package com.pocketstream.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.documentfile.provider.DocumentFile
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.pocketstream.app.PocketStreamApp
import com.pocketstream.app.R
import com.pocketstream.app.playback.SessionManager
import com.pocketstream.app.server.StreamingForegroundService
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var app: PocketStreamApp
    private lateinit var btnServerToggle: Button
    private lateinit var tvServerBanner: TextView
    private lateinit var scanProgressBarWrap: View
    private lateinit var tvScanStatus: TextView
    private lateinit var onboardingBanner: View
    private lateinit var bottomNav: BottomNavigationView

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        if (treeUri != null) {
            onFolderSelected(treeUri)
        }
    }

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        safeStartServer()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        app = application as PocketStreamApp

        val rootLayout = findViewById<View>(R.id.rootLayout)
        val topBar = findViewById<View>(R.id.topBar)
        btnServerToggle = findViewById(R.id.btnServerToggle)
        tvServerBanner = findViewById(R.id.tvServerBanner)
        scanProgressBarWrap = findViewById(R.id.scanProgressBarWrap)
        tvScanStatus = findViewById(R.id.tvScanStatus)
        onboardingBanner = findViewById(R.id.onboardingBanner)
        bottomNav = findViewById(R.id.bottomNav)

        applySystemBarInsets(rootLayout, topBar, bottomNav)

        findViewById<Button>(R.id.btnSelectFirstFolder).setOnClickListener {
            launchFolderPicker()
        }

        btnServerToggle.setOnClickListener {
            toggleServer()
        }
        tvServerBanner.setOnClickListener {
            if (!StreamingForegroundService.status.value.running) {
                toggleServer()
            }
        }

        setupBottomNav()
        observeState()

        if (savedInstanceState == null) {
            showFragment(HomeFragment())
        }
    }

    private fun applySystemBarInsets(root: View, topBar: View, bottomNav: View) {
        val topPadBase = topBar.paddingTop
        val botPadBase = bottomNav.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            topBar.setPadding(
                topBar.paddingLeft,
                topPadBase + sys.top,
                topBar.paddingRight,
                topBar.paddingBottom
            )
            bottomNav.setPadding(
                bottomNav.paddingLeft,
                bottomNav.paddingTop,
                bottomNav.paddingRight,
                botPadBase + sys.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    fun toggleServer() {
        if (StreamingForegroundService.status.value.running) {
            runCatching { StreamingForegroundService.stop(this) }
                .onFailure { Toast.makeText(this, "Stop error: ${it.message}", Toast.LENGTH_LONG).show() }
        } else {
            startServerWithPermissionCheck()
        }
    }

    fun launchFolderPicker() {
        folderPickerLauncher.launch(null)
    }

    private fun onFolderSelected(treeUri: Uri) {
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            contentResolver.takePersistableUriPermission(treeUri, flags)
            val name = DocumentFile.fromTreeUri(this, treeUri)?.name ?: treeUri.lastPathSegment ?: "Media Folder"
            app.repository.upsertFolder(treeUri.toString(), name, accessible = true)
            lifecycleScope.launch {
                val res = app.mediaScanner.scanAllFolders(forceFullRescan = false)
                if (res.errors.isNotEmpty()) {
                    Toast.makeText(this@MainActivity, res.errors.first(), Toast.LENGTH_LONG).show()
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Could not access folder: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun startServerWithPermissionCheck() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            safeStartServer()
        }
    }

    private fun safeStartServer() {
        runCatching {
            StreamingForegroundService.start(this)
        }.onFailure {
            Toast.makeText(this, "Failed to start server: ${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun setupBottomNav() {
        bottomNav.setOnItemSelectedListener { item ->
            val frag: Fragment = when (item.itemId) {
                R.id.nav_home -> HomeFragment()
                R.id.nav_movies -> LibraryBrowseFragment.newInstance(LibraryBrowseFragment.Mode.MOVIES)
                R.id.nav_series -> LibraryBrowseFragment.newInstance(LibraryBrowseFragment.Mode.SERIES)
                R.id.nav_remote -> RemoteControlFragment()
                R.id.nav_settings -> SettingsFragment()
                else -> HomeFragment()
            }
            showFragment(frag)
            true
        }
    }

    private fun showFragment(fragment: Fragment) {
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()
    }

    private fun observeState() {
        lifecycleScope.launch {
            app.repository.libraryVersion.collect {
                val hasFolders = app.repository.getFolders().isNotEmpty()
                onboardingBanner.visibility = if (hasFolders) View.GONE else View.VISIBLE
            }
        }

        lifecycleScope.launch {
            app.mediaScanner.progress.collect { p ->
                if (p.isScanning) {
                    scanProgressBarWrap.visibility = View.VISIBLE
                    tvScanStatus.text = "Scanning ${p.currentFolder} (${p.filesScanned} files)..."
                } else {
                    scanProgressBarWrap.visibility = View.GONE
                }
            }
        }

        lifecycleScope.launch {
            StreamingForegroundService.status.collect { st ->
                if (st.error != null) {
                    Toast.makeText(this@MainActivity, st.error, Toast.LENGTH_LONG).show()
                }
                if (st.running) {
                    btnServerToggle.text = "Stop Server"
                    btnServerToggle.backgroundTintList =
                        ContextCompat.getColorStateList(this@MainActivity, R.color.ps_surface_elevated)
                    val primaryUrl = st.urls.firstOrNull() ?: "http://192.168.43.1:${st.port}"
                    val pinText = if (st.requirePin) " • PIN: ${st.pin}" else " • Open LAN"
                    val remoteCount = app.sessionManager.getActiveSessions()
                        .count { it.sessionId != SessionManager.LOCAL_PHONE_SESSION_ID }
                    tvServerBanner.text = "LIVE: $primaryUrl$pinText • $remoteCount device(s)"
                    tvServerBanner.setTextColor(getColor(R.color.ps_green))
                } else {
                    btnServerToggle.text = "Start Server"
                    btnServerToggle.backgroundTintList =
                        ContextCompat.getColorStateList(this@MainActivity, R.color.ps_accent)
                    tvServerBanner.text = "Offline Server Stopped • Enable Hotspot & tap Start Server"
                    tvServerBanner.setTextColor(getColor(R.color.ps_text_secondary))
                }
            }
        }

        lifecycleScope.launch {
            app.sessionManager.sessionList.collect {
                val st = StreamingForegroundService.status.value
                if (st.running) {
                    val primaryUrl = st.urls.firstOrNull() ?: "http://192.168.43.1:${st.port}"
                    val pinText = if (st.requirePin) " • PIN: ${st.pin}" else " • Open LAN"
                    val remoteCount = it.count { s -> s.sessionId != SessionManager.LOCAL_PHONE_SESSION_ID }
                    tvServerBanner.text = "LIVE: $primaryUrl$pinText • $remoteCount device(s)"
                }
            }
        }
    }
}
