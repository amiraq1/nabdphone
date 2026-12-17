package com.amnabd.nabdphone

import java.util.concurrent.atomic.AtomicBoolean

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
    private val onStopLogged: ((reason: String) -> Unit)? = null
) {
    private val halted = AtomicBoolean(false)

    fun isHalted(): Boolean = halted.get()

    /**
     * Returns null when touch monitoring is healthy and control is not halted by a user touch,
     * otherwise the fail-closed refusal reason.
     */
    fun checkRefusal(): String? {
        if (!isMonitoringAvailable()) return REASON_MONITOR_UNAVAILABLE
        if (halted.get()) return REASON_USER_TOUCH
        return null
    }

    /**
     * Called when a real user touch is detected. Halts continuous control with no auto-resume,
     * cancels any ongoing gesture wait, cancels only the approvals that were already pending at the
     * moment of the touch (never approving and never cancelling a future request), and logs the reason.
     */
    fun onRealUserTouch() {
        val pendingIds = try {
            approvalQueue?.pending()?.map { it.requestId }.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val newlyHalted = halted.compareAndSet(false, true)
        try { onCancelGesture() } catch (_: Exception) { }
        for (id in pendingIds) {
            try { approvalQueue?.cancelForUserTouch(id) } catch (_: Exception) { }
        }
        if (newlyHalted) {
            try { onStopLogged?.invoke(REASON_USER_TOUCH) } catch (_: Exception) { }
        }
    }

    /**
     * Atomically cancels only [requestId] if it is still pending after the UI-button grace window.
     * Halts control and logs the stop reason only if [requestId] itself was cancelled, so an already
     * resolved/removed request can never cancel a newer request or halt control.
     */
    fun onPendingApprovalTouchTimedOut(requestId: String): Boolean {
        val cancelledThisRequest = try {
            approvalQueue?.cancelForUserTouch(requestId) == true
        } catch (_: Exception) {
            false
        }
        if (!cancelledThisRequest) return false
        val newlyHalted = halted.compareAndSet(false, true)
        try { onCancelGesture() } catch (_: Exception) { }
        if (newlyHalted) {
            try { onStopLogged?.invoke(REASON_USER_TOUCH) } catch (_: Exception) { }
        }
        return true
    }

    /** Explicit decision to resume control after a user-touch halt. */
    fun resume() {
        halted.set(false)
    }

    companion object {
        const val REASON_USER_TOUCH = "user_touch"
        const val REASON_MONITOR_UNAVAILABLE = "touch_monitor_unavailable"
    }
}
