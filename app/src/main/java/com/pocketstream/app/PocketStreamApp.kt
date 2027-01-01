package com.pocketstream.app

import android.app.Application
import com.pocketstream.app.data.db.MediaRepository
import com.pocketstream.app.data.db.PocketStreamDbHelper
import com.pocketstream.app.playback.AndroidAudioSyncEngine
import com.pocketstream.app.playback.SessionManager
import com.pocketstream.app.scanner.MediaScanner
import com.pocketstream.app.server.PocketHttpServer
import com.pocketstream.app.server.SecurityManager
import com.pocketstream.app.server.StreamingForegroundService
import com.pocketstream.app.thumbnails.ThumbnailManager

class PocketStreamApp : Application() {

    lateinit var dbHelper: PocketStreamDbHelper
        private set
    lateinit var repository: MediaRepository
        private set
    lateinit var mediaScanner: MediaScanner
        private set
    lateinit var thumbnailManager: ThumbnailManager
        private set
    lateinit var audioSyncEngine: AndroidAudioSyncEngine
        private set
    lateinit var sessionManager: SessionManager
        private set
    lateinit var securityManager: SecurityManager
        private set
    lateinit var httpServer: PocketHttpServer
        private set

    override fun onCreate() {
        super.onCreate()
        StreamingForegroundService.ensureNotificationChannel(this)

        dbHelper = PocketStreamDbHelper(this)
        repository = MediaRepository(dbHelper)
        mediaScanner = MediaScanner(this, repository)
        thumbnailManager = ThumbnailManager(this)
        audioSyncEngine = AndroidAudioSyncEngine(this)
        sessionManager = SessionManager(repository, audioSyncEngine)

        val settings = repository.getSettings()
        securityManager = SecurityManager(
            initialPin = settings.accessPin.ifBlank { null },
            requirePin = settings.requirePin
        )
        if (settings.accessPin != securityManager.currentPin) {
            repository.saveSettings(settings.copy(accessPin = securityManager.currentPin))
        }
        thumbnailManager.maxDiskCacheBytes = settings.thumbnailCacheMaxMb.toLong() * 1024L * 1024L

        httpServer = PocketHttpServer(
            context = this,
            repository = repository,
            thumbnailManager = thumbnailManager,
            sessionManager = sessionManager,
            securityManager = securityManager
        )
    }
}
