package com.amnabd.nabdphone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import kotlin.concurrent.thread

class BridgeService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val notif = buildNotif()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        // Bind off the main thread. The foreground notification above is only the "starting"
        // state: if bind() fails it is replaced by an error and the service stops, so the
        // notification never claims a server that is not listening.
        val appContext = applicationContext
        thread(name = "nabd-start") {
            val result = LocalServer.start(appContext)
            if (result is LocalServer.StartResult.Failed) {
                Handler(Looper.getMainLooper()).post { showBindFailureAndStop() }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE) {
            Prefs.prefs(this).edit().putBoolean(Prefs.KEY_PAUSE, true).apply()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() { LocalServer.stop(); super.onDestroy() }

    private fun showBindFailureAndStop() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildBindFailedNotif())
        // Keep the error notification visible after the service stops.
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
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
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_online)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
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
        private const val CHANNEL = "bridge"
        private const val NOTIF_ID = 1001
    }
}
