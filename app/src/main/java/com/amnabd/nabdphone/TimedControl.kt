package com.amnabd.nabdphone

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Pure JVM, memory-only timed control session.
 *
 * Uses a monotonic [clock] (in production, [SystemClock.elapsedRealtime]) so wall-clock
 * adjustments cannot extend an active session, and stores nothing on disk so any process or
 * service restart clears the timed grant.
 */
class TimedControl(private val clock: () -> Long = System::currentTimeMillis) {
    private val lock = Any()
    private var expiresAtMs: Long? = null

    fun start(durationMs: Long): Long {
        require(durationMs in 1..MAX_DURATION_MS) { "durationMs must be in 1..$MAX_DURATION_MS" }
        synchronized(lock) {
            val exp = clock() + durationMs
            expiresAtMs = exp
            return exp
        }
    }

    fun clear() {
        synchronized(lock) {
            expiresAtMs = null
        }
    }

    /** Unconditionally clears any in-memory timer and invokes [disablePersisted] at process start. */
    fun resetOnProcessStart(disablePersisted: () -> Unit) {
        clear()
        disablePersisted()
    }

    /**
     * Unconditionally clears any in-memory timer and invokes [onRevoke] (which disables
     * control_enabled and bumps the stop epoch) on Revoke All, regardless of timed vs manual mode.
     */
    fun revokeControl(onRevoke: () -> Unit) {
        clear()
        onRevoke()
    }

    fun isActive(): Boolean = synchronized(lock) { expiresAtMs != null }

    fun remainingMs(): Long? = synchronized(lock) {
        val exp = expiresAtMs ?: return@synchronized null
        (exp - clock()).coerceAtLeast(0L)
    }

    fun isExpired(): Boolean = synchronized(lock) {
        val exp = expiresAtMs ?: return@synchronized false
        clock() >= exp
    }

    /**
     * Atomically clears the session and invokes [onExpired] if the deadline has been reached.
     * Returns true when this call expired an active session.
     */
    fun expireIfDue(onExpired: () -> Unit): Boolean {
        val due = synchronized(lock) {
            val exp = expiresAtMs ?: return@synchronized false
            if (clock() < exp) return@synchronized false
            expiresAtMs = null
            true
        }
        if (due) onExpired()
        return due
    }

    companion object {
        const val DURATION_15_MIN_MS = 15 * 60_000L
        const val DURATION_1_HOUR_MS = 60 * 60_000L
        const val MAX_DURATION_MS = 24 * 60 * 60_000L
    }
}

/** Process-wide memory-only gate for timed control on Android. */
object TimedControlGate {
    val timer = TimedControl { SystemClock.elapsedRealtime() }
    private val main = Handler(Looper.getMainLooper())
    private var expiryRunnable: Runnable? = null

    @Synchronized
    fun start(ctx: Context, durationMs: Long) {
        cancelScheduled()
        timer.start(durationMs)
        val appCtx = ctx.applicationContext
        val r = Runnable { checkAndExpire(appCtx) }
        expiryRunnable = r
        main.postDelayed(r, durationMs)
    }

    @Synchronized
    fun clear() {
        cancelScheduled()
        timer.clear()
    }

    /**
     * Called once per OS process from [NabdPhoneApplication.onCreate]: clears any in-memory timer
     * and forces [Prefs.KEY_CONTROL_ENABLED] to false (for both timed and manual sessions).
     */
    @Synchronized
    fun resetControlOnProcessStart(ctx: Context) {
        cancelScheduled()
        val appCtx = ctx.applicationContext
        timer.resetOnProcessStart {
            Prefs.prefs(appCtx).edit().putBoolean(Prefs.KEY_CONTROL_ENABLED, false).commit()
            Prefs.clearSessionAllowlists(appCtx)
        }
    }

    @Synchronized
    fun clearAndDisableIfActive(ctx: Context) {
        val wasActive = timer.isActive()
        cancelScheduled()
        timer.clear()
        if (wasActive) {
            disableControl(ctx.applicationContext, "cleared")
        }
    }

    @Synchronized
    fun disableForScreenLock(ctx: Context) {
        cancelScheduled()
        timer.clear()
        disableControl(ctx.applicationContext, "screen_locked")
    }

    @Synchronized
    fun stopControl(ctx: Context, reason: String) {
        val appCtx = ctx.applicationContext
        val wasActive = Prefs.controlEnabled(appCtx) || timer.isActive()
        cancelScheduled()
        timer.clear()
        if (wasActive) {
            disableControl(appCtx, reason)
        } else {
            PhoneAccessibilityService.instance?.stopEpochTracker?.bump()
        }
        PhoneAccessibilityService.instance?.cancelActiveGesture()
    }

    @Synchronized
    fun forceDisable(ctx: Context) {
        val wasActive = timer.isActive()
        cancelScheduled()
        val appCtx = ctx.applicationContext
        timer.revokeControl {
            disableControl(appCtx, if (wasActive) "revoked" else null)
            Prefs.clearSessionAllowlists(appCtx)
        }
    }

    fun checkAndExpire(ctx: Context): Boolean {
        val appCtx = ctx.applicationContext
        return timer.expireIfDue {
            synchronized(this) { cancelScheduled() }
            disableControl(appCtx, "expired")
        }
    }

    private fun cancelScheduled() {
        expiryRunnable?.let { main.removeCallbacks(it) }
        expiryRunnable = null
    }

    private fun disableControl(ctx: Context, reason: String?) {
        Prefs.prefs(ctx).edit()
            .putBoolean(Prefs.KEY_CONTROL_ENABLED, false)
            .commit()
        PhoneAccessibilityService.instance?.stopEpochTracker?.bump()
        // Every stop path (lock, revoke, expiry, settings) releases gesture waiters,
        // not only the explicit stopControl path.
        PhoneAccessibilityService.instance?.cancelActiveGesture()
        StopControlTileService.requestTileUpdate(ctx)
        if (reason != null) {
            try {
                OperationLog.append(ctx, "timed_control", "system", reason)
            } catch (_: Exception) {
            }
        }
    }
}
