package com.amnabd.nabdphone

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import kotlin.concurrent.thread

class BridgeService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var failed = false
    private val workerStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val networkGate = NetworkChangeGate()
    private var registeredNetworkCallback: ConnectivityManager.NetworkCallback? = null

    private val networkRestartRunnable: Runnable = object : Runnable {
        override fun run() {
            thread(name = "nabd-net-check") {
                if (failed || !LocalServer.running) return@thread
                if (Prefs.pauseOn(this@BridgeService) || !Prefs.netMode(this@BridgeService).external) return@thread
                val snap = AndroidNetwork.forEnvironment(this@BridgeService)
                val now = System.currentTimeMillis()
                if (networkGate.shouldRestart(snap, now)) {
                    try {
                        startService(Intent(this@BridgeService, BridgeService::class.java).setAction(ACTION_RESTART_TUNNEL))
                    } catch (_: Exception) {
                    }
                } else {
                    val retryMs = networkGate.retryAfterMs(snap, now)
                    if (retryMs > 0L) {
                        main.removeCallbacks(this)
                        main.postDelayed(this, retryMs)
                    }
                }
            }
        }
    }

    private val tunnelListener = TunnelSupervisor.Listener { main.post { refreshNotification() } }

    private val screenLockReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                if (Prefs.controlEnabled(this@BridgeService) || TimedControlGate.timer.isActive()) {
                    TimedControlGate.disableForScreenLock(this@BridgeService)
                }
            }
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Prefs.KEY_PAUSE || key == Prefs.KEY_NET_MODE || key == Prefs.KEY_TS_HOSTNAME) {
            thread(name = "nabd-reconcile") { reconcileTunnel() }
            main.post { refreshNotification() }
        } else if (key == Prefs.KEY_CONTROL_ENABLED || key == Prefs.KEY_FREE_CONTROL) {
            main.post { refreshNotification() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        registerReceiver(screenLockReceiver, android.content.IntentFilter(Intent.ACTION_SCREEN_OFF))
    }

    @SuppressLint("ApplySharedPref")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // First statement, before any other work: Android 14-16 throw
        // ForegroundServiceDidNotStartInTimeException if startForeground() is late. This also covers
        // the pause action and a sticky restart (null intent), which must still call it once.
        enterForeground()
        if (intent?.action == ACTION_PAUSE) {
            // Pause closes every way in: reads are refused, the pairing window shuts, the tunnel stops.
            OneTaskAllow.get(this).onPause()
            TimedControlGate.clearAndDisableIfActive(this)
            unregisterNetworkCallback()
            // Single pause entry point: flag first (MCP stops at once), then session and
            // pending codes cancelled under the pairing lock.
            AndroidBridgeBackend(this).pause()
            TunnelSupervisor.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP_CONTROL) {
            TimedControlGate.stopControl(this, "notif_stop")
            refreshNotification()
            return START_STICKY
        }
        if (intent?.action == ACTION_RESTART_TUNNEL) {
            thread(name = "nabd-tunnel-restart") {
                TunnelSupervisor.stop()
                reconcileTunnel()
            }
            return START_STICKY
        }
        startWorkerOnce()
        return START_STICKY
    }

    private fun enterForeground() {
        val notif = buildNotif()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startWorkerOnce() {
        if (!workerStarted.compareAndSet(false, true)) return
        TunnelSupervisor.addListener(tunnelListener)
        Prefs.prefs(this).registerOnSharedPreferenceChangeListener(prefsListener)
        // Bind off the main thread, after the foreground notification is up. That notification is only
        // the "starting" state: if bind() fails it is replaced by an error and the service stops, so
        // it never claims a server that is not listening. The tunnel starts only after the local
        // server is up (it forwards to it) and never while paused or in LOCAL_ONLY.
        val appContext = applicationContext
        thread(name = "nabd-start") {
            val result = LocalServer.start(appContext)
            if (result is LocalServer.StartResult.Failed) {
                main.post { showBindFailureAndStop() }
            } else {
                reconcileTunnel()
            }
        }
    }
    override fun onDestroy() {
        try { unregisterReceiver(screenLockReceiver) } catch (_: Exception) {}
        OneTaskAllow.get(this).onBridgeStopped()
        TimedControlGate.clearAndDisableIfActive(this)
        unregisterNetworkCallback()
        Prefs.prefs(this).unregisterOnSharedPreferenceChangeListener(prefsListener)
        TunnelSupervisor.removeListener(tunnelListener)
        TunnelSupervisor.stop()
        LocalServer.stop()
        super.onDestroy()
    }

    /** Makes the tunnel match the settings: stopped when paused or local-only, otherwise running. */
    private fun reconcileTunnel() {
        if (failed || !LocalServer.running) return
        val mode = Prefs.netMode(this)
        if (Prefs.pauseOn(this) || !mode.external) {
            unregisterNetworkCallback()
            TunnelSupervisor.stop()
        } else {
            registerNetworkCallback()
            TunnelSupervisor.start(this, mode, Prefs.tsHostname(this))
        }
    }

    @Synchronized
    private fun registerNetworkCallback() {
        if (registeredNetworkCallback != null) return
        networkGate.reset(AndroidNetwork.forEnvironment(this))
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            private fun scheduleCheck() {
                main.removeCallbacks(networkRestartRunnable)
                main.postDelayed(networkRestartRunnable, 2_000L)
            }
            override fun onAvailable(network: Network) { scheduleCheck() }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) { scheduleCheck() }
            override fun onLost(network: Network) { scheduleCheck() }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            registeredNetworkCallback = cb
        } catch (_: SecurityException) {
        } catch (_: RuntimeException) {
        }
    }

    @Synchronized
    private fun unregisterNetworkCallback() {
        main.removeCallbacks(networkRestartRunnable)
        val cb = registeredNetworkCallback ?: return
        registeredNetworkCallback = null
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        } catch (_: RuntimeException) {
        }
    }

    private fun showBindFailureAndStop() {
        failed = true
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildBindFailedNotif())
        // Keep the error notification visible after the service stops.
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    private fun refreshNotification() {
        if (failed) return
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotif())
    }

    private fun statusText(): String {
        val tunnel = TunnelSupervisor.state
        val paused = Prefs.pauseOn(this)
        val base = when (BridgeStatus.of(paused, Prefs.netMode(this), tunnel)) {
            BridgeStatus.LOCAL -> getString(R.string.notif_text)
            BridgeStatus.TAILNET -> getString(R.string.notif_text_tailnet, TunnelSupervisor.readyHost().orEmpty())
            BridgeStatus.FUNNEL -> getString(R.string.notif_text_funnel, TunnelSupervisor.readyHost().orEmpty())
            BridgeStatus.TUNNEL_STARTING -> getString(R.string.notif_text_tunnel_starting)
            BridgeStatus.AUTH_REQUIRED -> getString(R.string.notif_text_auth_required)
            BridgeStatus.TUNNEL_FAILED -> getString(R.string.notif_text_tunnel_failed)
            BridgeStatus.PAUSED -> getString(R.string.notif_text_paused)
        }
        return BridgeStatus.formatNotificationText(
            baseText = base,
            controlEnabled = Prefs.controlEnabled(this),
            freeControlOn = Prefs.freeControlOn(this),
            paused = paused,
            freeControlLabel = getString(R.string.notif_free_control_active)
        )
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_LOW))
    }

    private fun buildNotif(): Notification {
        val pauseIntent = PendingIntent.getService(
            this, 0, Intent(this, BridgeService::class.java).setAction(ACTION_PAUSE),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopControlIntent = PendingIntent.getService(
            this, 1, Intent(this, BridgeService::class.java).setAction(ACTION_STOP_CONTROL),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopControlAction = NotificationCompat.Action.Builder(
            0, getString(R.string.notif_stop_control), stopControlIntent
        ).setAuthenticationRequired(false).build()
        val publicNotif = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_online)
            .setContentTitle(getString(R.string.notif_title))
            .addAction(stopControlAction)
            .setOngoing(true)
            .build()
        val text = statusText()
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_online)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotif)
            .addAction(stopControlAction)
            .addAction(0, getString(R.string.notif_pause), pauseIntent)
            .setOngoing(true)
            .build()
    }

    private fun buildBindFailedNotif(): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(getString(R.string.notif_bind_failed_title))
            .setContentText(getString(R.string.notif_bind_failed_text))
            .setStyle(NotificationCompat.BigTextStyle().bigText(getString(R.string.notif_bind_failed_text)))
            .setOngoing(false)
            .setAutoCancel(true)
            .build()

    companion object {
        const val ACTION_PAUSE = "com.amnabd.nabdphone.action.PAUSE"
        const val ACTION_STOP_CONTROL = "com.amnabd.nabdphone.action.STOP_CONTROL"
        const val ACTION_RESTART_TUNNEL = "com.amnabd.nabdphone.action.RESTART_TUNNEL"
        private const val CHANNEL = "bridge"
        private const val NOTIF_ID = 1001
    }
}
