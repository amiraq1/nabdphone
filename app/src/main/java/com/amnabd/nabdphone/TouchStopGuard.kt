package com.amnabd.nabdphone

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure JVM guard for "stop on real user touch":
 * - If touch monitoring is unavailable ([isMonitoringAvailable] == false), control refuses fail-closed
 *   ([REASON_MONITOR_UNAVAILABLE]).
 * - If a real user touch is observed during control ([onRealUserTouch]), any ongoing gesture is
 *   cancelled, any pending approval is cancelled (never approved), and continuous control halts
 *   ([REASON_USER_TOUCH]) with no automatic resume; only an explicit [resume] clears the halt.
 */
class TouchStopGuard(
    private val isMonitoringAvailable: () -> Boolean = { true },
    private val onCancelGesture: () -> Unit = {},
    private val approvalQueue: ApprovalQueue? = null,
    private val onStopLogged: ((reason: String) -> Unit)? = null,
    private val readPendingIds: () -> List<String> = { approvalQueue?.pending()?.map { it.requestId }.orEmpty() },
    private val cancelPendingForTouch: (String) -> Boolean = { id -> approvalQueue?.cancelForUserTouch(id) == true },
    private val isSessionActive: () -> Boolean = { false },
    private val onSessionHalted: (() -> Unit)? = null
) {
    private val halted = AtomicBoolean(false)
    private val activeControlCount = AtomicInteger(0)
    private val stopEpoch = AtomicLong(0)

    fun isHalted(): Boolean = halted.get()

    fun currentStopEpoch(): Long = stopEpoch.get()

    /** Records a pause or control-disable transition so any in-flight request rejects even after resume. */
    fun onPaused() {
        stopEpoch.incrementAndGet()
    }

    /** Marks that a control tool or command plan is actively executing. */
    fun beginControl() {
        activeControlCount.incrementAndGet()
    }

    /** Balances [beginControl] when the control tool or command plan finishes. */
    fun endControl() {
        activeControlCount.updateAndGet { if (it > 0) it - 1 else 0 }
    }

    /**
     * Returns null when touch monitoring is healthy, control is not halted by a user touch,
     * and (if [expectedEpoch] is provided) no stop/pause has occurred since [expectedEpoch].
     */
    fun checkRefusal(expectedEpoch: Long? = null): String? {
        if (!isMonitoringAvailable()) return REASON_MONITOR_UNAVAILABLE
        if (halted.get()) return REASON_USER_TOUCH
        if (expectedEpoch != null && stopEpoch.get() != expectedEpoch) return REASON_USER_TOUCH
        return null
    }

    /**
     * Called when a real user touch is detected. Halts continuous control with no auto-resume,
     * cancels any ongoing gesture wait, cancels only the approvals that were already pending at the
     * moment of the touch (never approving and never cancelling a future request), and logs the reason.
     */
    fun onRealUserTouch() {
        var pendingReadFailed = false
        val pendingIds = try {
            readPendingIds()
        } catch (_: Exception) {
            pendingReadFailed = true
            emptyList()
        }
        val sessionActive = try {
            isSessionActive()
        } catch (_: Exception) {
            true
        }
        if (!pendingReadFailed && !sessionActive && activeControlCount.get() == 0 && pendingIds.isEmpty()) return
        val newlyHalted = halted.compareAndSet(false, true)
        if (newlyHalted) stopEpoch.incrementAndGet()
        try { onCancelGesture() } catch (_: Exception) { }
        for (id in pendingIds) {
            try { approvalQueue?.cancelForUserTouch(id) } catch (_: Exception) { }
        }
        if (newlyHalted) {
            try { onSessionHalted?.invoke() } catch (_: Exception) { }
            try { onStopLogged?.invoke(REASON_USER_TOUCH) } catch (_: Exception) { }
        }
    }

    /**
     * Atomically cancels only [requestId] if it is still pending after the UI-button grace window.
     * Halts control and logs the stop reason only if [requestId] itself was cancelled, so an already
     * resolved/removed request can never cancel a newer request or halt control.
     */
    fun onPendingApprovalTouchTimedOut(requestId: String): Boolean {
        var cancelFailed = false
        val cancelledThisRequest = try {
            cancelPendingForTouch(requestId)
        } catch (_: Exception) {
            cancelFailed = true
            false
        }
        if (!cancelledThisRequest && !cancelFailed) return false
        val newlyHalted = halted.compareAndSet(false, true)
        if (newlyHalted) stopEpoch.incrementAndGet()
        try { onCancelGesture() } catch (_: Exception) { }
        if (newlyHalted) {
            try { onStopLogged?.invoke(REASON_USER_TOUCH) } catch (_: Exception) { }
        }
        return cancelledThisRequest
    }

    /** Explicit decision to resume control after a user-touch halt. */
    fun resume() {
        halted.set(false)
    }

    companion object {
        const val REASON_USER_TOUCH = "user_touch"
        const val REASON_MONITOR_UNAVAILABLE = "touch_monitor_unavailable"

        /**
         * Updates [guard] from preference changes independently of UI overlays (such as the Pulse Orb).
         */
        fun applyPreferenceChange(
            key: String?,
            paused: Boolean,
            controlEnabled: Boolean,
            guard: TouchStopGuard
        ) {
            when (key) {
                Prefs.KEY_PAUSE -> if (paused) guard.onPaused() else guard.resume()
                Prefs.KEY_CONTROL_ENABLED -> if (controlEnabled) guard.resume() else guard.onPaused()
                null -> if (paused || !controlEnabled) guard.onPaused()
            }
        }
    }
}
