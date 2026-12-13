package com.amnabd.nabdphone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        // Restart only if user enabled "start on boot" (default OFF)
        if (!Prefs.prefs(context).getBoolean("start_on_boot", false)) return
        ContextCompat.startForegroundService(context, Intent(context, BridgeService::class.java))
    }
}