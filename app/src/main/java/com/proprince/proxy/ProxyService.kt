package com.proprince.proxy

import android.app.Activity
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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import java.util.concurrent.CopyOnWriteArraySet

class ProxyService : Service() {

    private var httpServer: HttpProxyServer? = null
    private var socksServer: Socks5ProxyServer? = null
    private var fileShareServer: FileShareServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val tickerHandler = Handler(Looper.getMainLooper())
    private var tickCount = 0

    private val tickerRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            TrafficStats.sampleOneSecond()
            notifyListeners()
            tickCount++
            if (tickCount % 2 == 0) {
                updateNotification()
            }
            tickerHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopProxy()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REFRESH_NOTIFICATION -> {
                if (isRunning) {
                    updateNotification()
                }
                return START_STICKY
            }
            ACTION_START_MIRROR -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
                startMirror(resultCode, resultData)
                return START_STICKY
            }
            ACTION_STOP_MIRROR -> {
                stopMirror()
                return START_STICKY
            }
            else -> {
                val config = ProxyPrefs.load(this)
                startProxy(config)
                return START_STICKY
            }
        }
    }

    private fun startProxy(config: ProxyConfig, includeMediaProjectionFgType: Boolean = false) {
        if (!config.httpEnabled && !config.socksEnabled) {
            lastError = "Enable at least HTTP/HTTPS or SOCKS5"
            notifyListeners()
            stopSelf()
            return
        }

        stopProxy()
        activeConfig = config

        promoteToForeground(includeMediaProjection = includeMediaProjectionFgType)

        try {
            if (config.httpEnabled) {
                httpServer = HttpProxyServer(
                    port = config.httpPort,
                    authEnabled = config.authEnabled,
                    username = config.username,
                    password = config.password
                ).apply { start() }
            }
            if (config.socksEnabled) {
                socksServer = Socks5ProxyServer(
                    port = config.socksPort,
                    authEnabled = config.authEnabled,
                    username = config.username,
                    password = config.password
                ).apply { start() }
            }

            fileShareServer = FileShareServer(
                context = applicationContext,
                port = FileShareServer.PORT
            ).apply { start() }
            activeFileShareServer = fileShareServer

            acquireWakeLock()
            acquireWifiLock()
            TrafficStats.onSessionStart()
            isRunning = true
            lastError = null
            tickCount = 0
            TrafficStats.addLog("Started (${buildEndpointSummary()})")
            updateNotification()
            notifyListeners()

            tickerHandler.removeCallbacks(tickerRunnable)
            tickerHandler.postDelayed(tickerRunnable, 1000L)
        } catch (e: Exception) {
            lastError = e.message ?: "Failed to start proxy/file server"
            stopProxy()
            stopSelf()
        }
    }

    private fun startMirror(resultCode: Int, resultData: Intent?) {
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            lastError = "Screen capture permission denied"
            notifyListeners()
            if (!isRunning) stopSelf()
            return
        }

        if (!isRunning) {
            val config = ProxyPrefs.load(this)
            startProxy(config, includeMediaProjectionFgType = true)
            if (!isRunning) return
        } else {
            // Upgrade foreground service type to include mediaProjection BEFORE getMediaProjection() (Android 14 requirement)
            promoteToForeground(includeMediaProjection = true)
        }

        try {
            ScreenMirrorEngine.start(
                context = applicationContext,
                resultCode = resultCode,
                resultData = resultData
            ) {
                mainHandler.post {
                    if (isRunning) {
                        if (!ScreenMirrorEngine.isCapturing) {
                            promoteToForeground(includeMediaProjection = false)
                        }
                        updateNotification()
                    }
                    notifyListeners()
                }
            }
            lastError = null
            updateNotification()
            notifyListeners()
        } catch (e: Exception) {
            lastError = e.message ?: "Failed to start screen mirroring"
            ScreenMirrorEngine.stop()
            if (isRunning) {
                promoteToForeground(includeMediaProjection = false)
                updateNotification()
            }
            notifyListeners()
        }
    }

    private fun stopMirror() {
        ScreenMirrorEngine.stop()
        if (isRunning) {
            promoteToForeground(includeMediaProjection = false)
            updateNotification()
        }
        notifyListeners()
    }

    private fun promoteToForeground(includeMediaProjection: Boolean) {
        val notification = buildNotification()
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (includeMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgType)
    }

    private fun stopProxy() {
        tickerHandler.removeCallbacks(tickerRunnable)
        ScreenMirrorEngine.stop()
        httpServer?.stop()
        httpServer = null
        socksServer?.stop()
        socksServer = null
        fileShareServer?.stop()
        fileShareServer = null
        activeFileShareServer = null
        releaseWifiLock()
        releaseWakeLock()

        val wasRunning = isRunning
        isRunning = false
        TrafficStats.onSessionStop()
        if (wasRunning) {
            TrafficStats.addLog("Servers stopped")
        }
        if (wasRunning || lastError != null) {
            notifyListeners()
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ProPrince::ProxyWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(lockMode, "ProPrince::ProxyWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWifiLock() {
        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Pro Prince Proxy",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps Pro Prince proxy, file share, and screen mirror active in background"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun updateNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildEndpointSummary(): String {
        val ip = NetworkUtils.getLocalIpInfo().primaryIp
        val cfg = activeConfig
        val parts = mutableListOf<String>()
        if (cfg.httpEnabled) parts.add("HTTP $ip:${cfg.httpPort}")
        if (cfg.socksEnabled) parts.add("SOCKS5 $ip:${cfg.socksPort}")
        parts.add("Web $ip:${FileShareServer.PORT}")
        if (ScreenMirrorEngine.isCapturing) parts.add("Mirror ON")
        return parts.joinToString(" • ")
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ProxyService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val down = TrafficStats.formatSpeed(TrafficStats.rxBytesPerSec)
        val up = TrafficStats.formatSpeed(TrafficStats.txBytesPerSec)
        val endpoint = buildEndpointSummary()

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_proxy)
            .setContentTitle("Pro Prince • $endpoint")
            .setContentText("↓ $down   ↑ $up   •   ${TrafficStats.getActiveConnections()} active")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPendingIntent)
            .addAction(0, "Stop", stopPendingIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        stopProxy()
        releaseWifiLock()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.proprince.proxy.ACTION_START"
        const val ACTION_STOP = "com.proprince.proxy.ACTION_STOP"
        const val ACTION_REFRESH_NOTIFICATION = "com.proprince.proxy.ACTION_REFRESH_NOTIFICATION"
        const val ACTION_START_MIRROR = "com.proprince.proxy.ACTION_START_MIRROR"
        const val ACTION_STOP_MIRROR = "com.proprince.proxy.ACTION_STOP_MIRROR"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "pro_prince_proxy_channel"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set

        val isMirroring: Boolean
            get() = ScreenMirrorEngine.isCapturing

        @Volatile
        var activeConfig: ProxyConfig = ProxyConfig(
            httpEnabled = true,
            httpPort = 8080,
            socksEnabled = false,
            socksPort = 1080,
            authEnabled = false,
            username = "",
            password = "",
            pin = ProxyPrefs.DEFAULT_PIN
        )
            private set

        @Volatile
        var lastError: String? = null
            private set

        @Volatile
        private var activeFileShareServer: FileShareServer? = null

        private val mainHandler = Handler(Looper.getMainLooper())
        private val listeners = CopyOnWriteArraySet<() -> Unit>()

        fun addStateListener(listener: () -> Unit) {
            listeners.add(listener)
        }

        fun removeStateListener(listener: () -> Unit) {
            listeners.remove(listener)
        }

        fun clearLastError() {
            lastError = null
        }

        fun invalidateShareSessions() {
            activeFileShareServer?.invalidateSessions()
        }

        private fun notifyListeners() {
            mainHandler.post {
                listeners.forEach { it.invoke() }
            }
        }
    }
}
