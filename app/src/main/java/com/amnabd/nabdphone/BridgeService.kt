package com.amnabd.nabdphone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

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
        LocalServer.start(this)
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

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "جسر MCP", NotificationManager.IMPORTANCE_LOW))
    }

    private fun buildNotif(): Notification {
        val pauseIntent = PendingIntent.getService(
            this, 0, Intent(this, BridgeService::class.java).setAction(ACTION_PAUSE),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_online)
            .setContentTitle("NabdPhone bridge")
            .setContentText("Local only: 127.0.0.1")
            .addAction(0, "Pause", pauseIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val ACTION_PAUSE = "com.amnabd.nabdphone.action.PAUSE"
        private const val CHANNEL = "bridge"
        private const val NOTIF_ID = 1001
    }
}