package com.amnabd.nabdphone

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.WindowManager
import com.amnabd.nabdphone.motion.Motion
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Owns the activity glow frame window.
 *
 * - TYPE_ACCESSIBILITY_OVERLAY of this app (no overlay permission needed),
 *   FLAG_NOT_TOUCHABLE + FLAG_NOT_FOCUSABLE: it can never block a touch,
 *   steal focus, hide from manual screenshots, or appear in the UI tree read by tools.
 * - Shows ONLY during `phone:control` tool execution with a ~600ms minimum
 *   visible duration, concurrent operations counter, and a safety timeout.
 * - Hides immediately (bypassing minimum duration) on pause, explicit control
 *   stop, screen lock, revoke, or when the user disables the toggle.
 * - Suppressed synchronously before tool screenshots and restored in all outcomes.
 */
internal class ActivityGlowController(
    private val service: AccessibilityService,
    private val foregroundPackage: () -> String?,
    private val isScreenLocked: () -> Boolean
) {
    companion object {
        const val TAG = "ActivityGlow"
        const val MIN_VISIBLE_MS = 600L
        const val SAFETY_TIMEOUT_MS = 30_000L
        const val SCREENSHOT_SUPPRESS_TIMEOUT_MS = 8000L
        const val SCREENSHOT_LATCH_MS = 160L
        const val WATCHDOG_MS = 500L
    }

    private val main = Handler(Looper.getMainLooper())
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val tracker = GlowTracker(MIN_VISIBLE_MS, SAFETY_TIMEOUT_MS)

    private var view: GlowFrameView? = null
    private var params: WindowManager.LayoutParams? = null
    private var screenshotSuppressedUntilMs = 0L
    private var phaseMs = 0.0
    private var lastFrameNs = 0L
    private var tickerRunning = false
    private var watchdogRunning = false

    @Volatile var showing = false
        private set

    @Volatile private var destroyed = false

    private val evaluateRunnable = Runnable {
        if (!destroyed) {
            try { evaluate() } catch (_: Exception) { failAndHide() }
        }
    }

    private val watchdog = object : Runnable {
        override fun run() {
            watchdogRunning = false
            if (destroyed) return
            try { evaluate() } catch (_: Exception) { failAndHide() }
            if (!destroyed && (showing || tracker.isActive(SystemClock.uptimeMillis()))) {
                scheduleWatchdog()
            }
        }
    }

    private fun scheduleWatchdog() {
        if (destroyed || watchdogRunning) return
        try {
            if (main.postDelayed(watchdog, WATCHDOG_MS)) {
                watchdogRunning = true
            }
        } catch (_: Exception) { }
    }

    private fun stopWatchdog() {
        watchdogRunning = false
        try { main.removeCallbacks(watchdog) } catch (_: Exception) { }
    }

    // ---- Control tool lifecycle ----

    fun beginControl() {
        if (destroyed) return
        try {
            val apply = {
                if (!destroyed) {
                    tracker.begin(SystemClock.uptimeMillis())
                    evaluate()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) apply()
            else main.post { try { apply() } catch (_: Exception) { failAndHide() } }
        } catch (_: Exception) { }
    }

    fun endControl() {
        if (destroyed) return
        try {
            val apply = {
                if (!destroyed) {
                    tracker.end(SystemClock.uptimeMillis())
                    evaluate()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) apply()
            else main.post { try { apply() } catch (_: Exception) { failAndHide() } }
        } catch (_: Exception) { }
    }

    /** Explicit stop / pause / lock / revoke / toggle off: hide now, bypassing minimum duration. */
    fun hideImmediately() {
        try {
            val apply = {
                tracker.hideImmediately()
                main.removeCallbacks(evaluateRunnable)
                teardown()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) apply()
            else main.post { try { apply() } catch (_: Throwable) { } }
        } catch (_: Throwable) { }
    }

    fun refresh() {
        if (destroyed) return
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) evaluate()
            else main.post { try { if (!destroyed) evaluate() } catch (_: Throwable) { } }
        } catch (_: Throwable) { }
    }

    /** Synchronous bounded hide before takeScreenshot, mirroring the orb. */
    fun suppressForScreenshot() {
        try {
            if (destroyed) return
            val apply = {
                screenshotSuppressedUntilMs =
                    SystemClock.uptimeMillis() + SCREENSHOT_SUPPRESS_TIMEOUT_MS
                evaluate()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) apply() else {
                val latch = CountDownLatch(1)
                main.post { try { apply() } finally { latch.countDown() } }
                try { latch.await(SCREENSHOT_LATCH_MS, TimeUnit.MILLISECONDS) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            }
        } catch (_: Throwable) {
            // Best effort: WindowPolicy already allows our own overlay through.
        }
    }

    fun resumeAfterScreenshot() {
        try {
            val apply = { screenshotSuppressedUntilMs = 0L; evaluate() }
            if (Looper.myLooper() == Looper.getMainLooper()) apply()
            else main.post { try { apply() } catch (_: Throwable) { } }
        } catch (_: Throwable) { }
    }

    fun destroy() {
        destroyed = true
        try { main.removeCallbacks(watchdog) } catch (_: Exception) { }
        try { main.removeCallbacks(evaluateRunnable) } catch (_: Exception) { }
        hideImmediately()
    }

    // ---- Evaluation ----

    private fun evaluate() {
        if (destroyed) return
        val now = SystemClock.uptimeMillis()
        main.removeCallbacks(evaluateRunnable)
        val fg = try { foregroundPackage() } catch (_: Exception) { null }
        val extras = try { Prefs.extraSensitive(service) } catch (_: Exception) { emptyList() }
        val intensity = deriveGlowIntensity(
            GlowInputs(
                glowEnabled = safeBool { Prefs.activityGlowOn(service) },
                paused = safeBool { Prefs.pauseOn(service) },
                bridgeRunning = LocalServer.running,
                screenLocked = try { isScreenLocked() } catch (_: Exception) { true },
                controlRunning = tracker.isActive(now),
                screenshotSuppressed = now < screenshotSuppressedUntilMs,
                foregroundBlocked = fg == WindowPolicy.SYSTEM_UI_PACKAGE ||
                    ReadPolicy.isSelf(fg) || SensitiveApps.isSensitive(fg, extras)
            )
        )
        if (intensity == GlowIntensity.HIDDEN) {
            if (view != null) teardown() else stopWatchdog()
            return
        }
        tracker.nextWakeDelayMs(now)?.let { delay ->
            main.postDelayed(evaluateRunnable, delay)
        }
        val v = ensureView() ?: run { failAndHide(); return }
        showing = true
        scheduleWatchdog()
        v.reducedMotion = isReducedNow()
        v.intensity = 1f
        if (v.reducedMotion) {
            stopFrameLoop()
            v.invalidate()
        } else {
            startFrameLoop()
        }
    }

    private fun ensureView(): GlowFrameView? {
        view?.let { return it }
        return try {
            val v = GlowFrameView(service)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            wm.addView(v, lp)
            view = v
            params = lp
            v
        } catch (e: Exception) {
            Log.w(TAG, "addView failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun teardown() {
        showing = false
        stopWatchdog()
        stopFrameLoop()
        val v = view
        view = null
        params = null
        if (v != null) {
            try { wm.removeView(v) }
            catch (e: Exception) { Log.w(TAG, "removeView failed: ${e.javaClass.simpleName}") }
        }
    }

    private fun failAndHide() {
        try { teardown() } catch (_: Throwable) { showing = false }
    }

    // ---- Breathing frame loop (only while visible) ----

    private fun startFrameLoop() {
        if (tickerRunning) return
        tickerRunning = true
        lastFrameNs = 0L
        try { Choreographer.getInstance().postFrameCallback(frameCallback) }
        catch (_: Exception) { tickerRunning = false }
    }

    private fun stopFrameLoop() {
        if (!tickerRunning) return
        tickerRunning = false
        try { Choreographer.getInstance().removeFrameCallback(frameCallback) }
        catch (_: Exception) { }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!tickerRunning) return
            try {
                val v = view ?: run { tickerRunning = false; return }
                val dtMs = if (lastFrameNs == 0L) 16.0
                    else ((frameTimeNanos - lastFrameNs) / 1_000_000.0).coerceIn(1.0, 50.0)
                lastFrameNs = frameTimeNanos
                phaseMs = (phaseMs + dtMs) % 60_000.0
                v.phaseMs = phaseMs.toFloat()
                v.invalidate()
                if (!tracker.isActive(SystemClock.uptimeMillis())) evaluate()
                if (!tickerRunning) return
                Choreographer.getInstance().postFrameCallback(this)
            } catch (_: Exception) { failAndHide() }
        }
    }

    private fun safeBool(block: () -> Boolean): Boolean =
        try { block() } catch (_: Exception) { false }

    private fun isReducedNow(): Boolean = try {
        Motion.reducedMotion(service) ||
            PulseOrbStateMachine.reducedMotionFor(
                Settings.Global.getFloat(
                    service.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
                )
            )
    } catch (_: Exception) { false }
}
