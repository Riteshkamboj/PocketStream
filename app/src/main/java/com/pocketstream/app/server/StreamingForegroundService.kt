package com.pocketstream.app.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.pocketstream.app.PocketStreamApp
import com.pocketstream.app.R
import com.pocketstream.app.ui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

data class ServerStatus(
    val running: Boolean = false,
    val urls: List<String> = emptyList(),
    val port: Int = 8080,
    val pin: String = "",
    val requirePin: Boolean = true,
    val error: String? = null
)

class StreamingForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServerAndSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                startServer()
            }
        }
        return START_STICKY
    }

    private fun startServer() {
        val app = application as PocketStreamApp
        val settings = app.repository.getSettings()
        app.httpServer.securityManager.requirePin = settings.requirePin
        app.thumbnailManager.maxDiskCacheBytes = settings.thumbnailCacheMaxMb.toLong() * 1024L * 1024L

        val notif = buildNotification("Starting on port ${settings.serverPort}...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        acquireWakeLock()

        Thread({
            try {
                if (!app.httpServer.isRunning()) {
                    app.httpServer.start(settings.serverPort, settings.maxSimultaneousStreams)
                }
                val ips = discoverLocalIps()
                val urls = ips.map { "http://$it:${app.httpServer.port}" }
                _status.value = ServerStatus(
                    running = true,
                    urls = urls,
                    port = app.httpServer.port,
                    pin = app.httpServer.securityManager.currentPin,
                    requirePin = app.httpServer.securityManager.requirePin
                )
                val summaryUrl = urls.firstOrNull() ?: "http://192.168.43.1:${app.httpServer.port}"
                val pinSuffix = if (app.httpServer.securityManager.requirePin) {
                    " • PIN ${app.httpServer.securityManager.currentPin}"
                } else ""
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIF_ID, buildNotification("$summaryUrl$pinSuffix"))
            } catch (e: Exception) {
                _status.value = ServerStatus(
                    running = false,
                    port = settings.serverPort,
                    error = "Failed to start server on port ${settings.serverPort}: ${e.message}"
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, "PocketStream-ServerStart").start()
    }

    private fun stopServerAndSelf() {
        val app = application as PocketStreamApp
        app.audioSyncEngine.stop()
        app.httpServer.stop()
        releaseWakeLock()
        _status.value = ServerStatus(
            running = false,
            port = app.repository.getSettings().serverPort,
            pin = app.httpServer.securityManager.currentPin,
            requirePin = app.httpServer.securityManager.requirePin
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketStream::ServerWakeLock").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        }
        if (wifiLock?.isHeld != true) {
            runCatching {
                val wm = applicationContext.getSystemService(WifiManager::class.java)
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "PocketStream::WifiLowLatency").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, StreamingForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("PocketStream Server Active")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_app_logo)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop Server", stopIntent).build())
            .build()
    }

    companion object {
        const val CHANNEL_ID = "pocketstream_server"
        const val NOTIF_ID = 1001
        const val ACTION_START = "com.pocketstream.action.START_SERVER"
        const val ACTION_STOP = "com.pocketstream.action.STOP_SERVER"

        private val _status = MutableStateFlow(ServerStatus())
        val status: StateFlow<ServerStatus> = _status.asStateFlow()

        fun ensureNotificationChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.notification_channel_desc)
            }
            nm.createNotificationChannel(ch)
        }

        fun start(context: Context) {
            val intent = Intent(context, StreamingForegroundService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, StreamingForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun refreshIps(app: PocketStreamApp) {
            val cur = _status.value
            if (!cur.running) return
            val ips = discoverLocalIps()
            _status.value = cur.copy(
                urls = ips.map { "http://$it:${app.httpServer.port}" },
                pin = app.httpServer.securityManager.currentPin,
                requirePin = app.httpServer.securityManager.requirePin
            )
        }

        fun discoverLocalIps(): List<String> {
            val result = mutableListOf<String>()
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            // Prioritize hotspot/Wi-Fi interfaces (ap0, wlan0, swlan0)
                            if (iface.name.contains("ap", ignoreCase = true) ||
                                iface.name.contains("wlan", ignoreCase = true)
                            ) {
                                result.add(0, ip)
                            } else {
                                result.add(ip)
                            }
                        }
                    }
                }
            }
            return result.distinct()
        }
    }
}
