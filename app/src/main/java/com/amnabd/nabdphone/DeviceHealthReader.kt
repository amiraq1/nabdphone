package com.amnabd.nabdphone

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat

/** Reads real device state into the pure [DeviceHealthSnapshot]. */
object DeviceHealthReader {
    fun snapshot(ctx: Context): DeviceHealthSnapshot {
        val app = ctx.applicationContext
        val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val accessibilityEnabled = Settings.Secure.getString(
            app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty().split(':').mapNotNull { ComponentName.unflattenFromString(it) }
            .any { it == ComponentName(app, PhoneAccessibilityService::class.java) }
        val notificationsEnabled = try {
            NotificationManagerCompat.from(app).areNotificationsEnabled()
        } catch (_: Exception) { false }
        val listenerEnabled = try {
            NotificationManagerCompat.getEnabledListenerPackages(app).contains(app.packageName)
        } catch (_: Exception) { false }
        val mode = Prefs.netMode(app)
        val tunnel = TunnelSupervisor.state
        val tunnelReady = tunnel is TunnelState.Ready && tunnel.mode == mode
        return DeviceHealthSnapshot(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            brand = Build.BRAND.orEmpty(),
            device = Build.DEVICE.orEmpty(),
            fingerprint = Build.FINGERPRINT.orEmpty(),
            accessibilityConnected = accessibilityEnabled && PhoneAccessibilityService.instance != null,
            ignoringBatteryOptimizations = try {
                pm?.isIgnoringBatteryOptimizations(app.packageName) == true
            } catch (_: Exception) { false },
            notificationsEnabled = notificationsEnabled,
            notificationListenerEnabled = listenerEnabled,
            bridgeRunning = LocalServer.running,
            netMode = mode,
            tunnelReady = tunnelReady
        )
    }
}

/** Opens a settings intent; falls back to this app's details screen if the ROM does not support it. */
object SafeSettingsLauncher {
    fun open(ctx: Context, intent: Intent): Boolean {
        val app = ctx.applicationContext
        val fallback = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", app.packageName, null)
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Exception) {
            try {
                app.startActivity(fallback)
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    fun intentFor(ctx: Context, id: CheckId): Intent? {
        val app = ctx.applicationContext
        return when (id) {
            CheckId.ACCESSIBILITY -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            CheckId.BATTERY -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            CheckId.NOTIFICATIONS -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
            CheckId.NOTIFICATION_LISTENER -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            CheckId.BRIDGE -> null
        }
    }
}
