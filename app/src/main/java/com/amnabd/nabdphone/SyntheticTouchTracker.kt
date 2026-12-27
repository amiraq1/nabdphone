package com.amnabd.nabdphone

/**
 * Distinguishes the agent's own AccessibilityService-dispatched gestures (`deviceId == 0` or `-1`)
 * from real physical user touches (`deviceId > 0`), including when `ACTION_OUTSIDE` arrives shortly
 * after `dispatchGesture` has already completed.
 */
internal class SyntheticTouchTracker(
    private val graceMs: Long = TouchWatchOverlay.SYNTHETIC_GRACE_MS
) {
    @Volatile private var active = false
    @Volatile private var pendingMatch = false
    @Volatile private var startUptimeMs = 0L
    @Volatile private var endUptimeMs = 0L

    fun isGestureActive(): Boolean = active

    @Synchronized
    fun onGestureStart(nowUptimeMs: Long) {
        active = true
        pendingMatch = true
        startUptimeMs = nowUptimeMs
        endUptimeMs = nowUptimeMs
    }

    @Synchronized
    fun onGestureEnd(nowUptimeMs: Long) {
        active = false
        endUptimeMs = nowUptimeMs
    }

    /**
     * Returns true at most once per dispatched gesture when `deviceId` is `0` or `-1`
     * (`KeyCharacterMap.VIRTUAL_KEYBOARD`) and arrives either during the gesture or within
     * [graceMs] after it ended, with an event timestamp from that gesture.
     */
    @Synchronized
    fun shouldIgnoreOutsideTouch(deviceId: Int, eventTimeMs: Long, nowUptimeMs: Long): Boolean {
        if ((deviceId != 0 && deviceId != -1) || !pendingMatch) return false
        val inWindow = active || (nowUptimeMs - endUptimeMs in 0L..graceMs)
        if (!inWindow || eventTimeMs < startUptimeMs - 50L) return false
        pendingMatch = false
        return true
    }
}
