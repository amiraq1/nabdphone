package com.amnabd.nabdphone

/**
 * Pure logic for the activity glow frame: a soft luminous border around the
 * screen edges that tells the person, at a glance, that a control tool is running.
 *
 * - Appears ONLY during `phone:control` tools (never during read-only tools or idle).
 * - Uses a concurrent operations counter (`activeCount`) with a minimum visible
 *   duration (~600ms) and a safety timeout, while immediate-hide signals
 *   (pause, stop, screen lock, revoke, toggle off) bypass the minimum duration.
 */
enum class GlowIntensity { HIDDEN, STRONG }

data class GlowInputs(
    /** User setting; default on, can be switched off entirely. */
    val glowEnabled: Boolean = true,
    val paused: Boolean = false,
    val bridgeRunning: Boolean = false,
    val screenLocked: Boolean = false,
    /** A phone:control tool call is executing (or within its ~600ms minimum display window). */
    val controlRunning: Boolean = false,
    /** A screenshot capture is in flight: the frame must not be in the shot. */
    val screenshotSuppressed: Boolean = false,
    /** Foreground is this app, a sensitive app, or SystemUI: stay out of the way. */
    val foregroundBlocked: Boolean = false
)

fun deriveGlowIntensity(inputs: GlowInputs): GlowIntensity = when {
    !inputs.glowEnabled -> GlowIntensity.HIDDEN
    inputs.paused -> GlowIntensity.HIDDEN
    inputs.screenLocked -> GlowIntensity.HIDDEN
    inputs.screenshotSuppressed -> GlowIntensity.HIDDEN
    inputs.foregroundBlocked -> GlowIntensity.HIDDEN
    !inputs.bridgeRunning -> GlowIntensity.HIDDEN
    !inputs.controlRunning -> GlowIntensity.HIDDEN
    else -> GlowIntensity.STRONG
}

/**
 * Pure state tracker for concurrent control operations, minimum visible duration (~600ms),
 * safety timeout, and immediate-hide bypass. Unit-testable on the JVM.
 */
class GlowTracker(
    val minVisibleMs: Long = 600L,
    val safetyTimeoutMs: Long = 30_000L
) {
    var activeCount: Int = 0
        private set
    private var minHoldUntilMs: Long = 0L
    private var safetyDeadlineMs: Long = 0L

    fun begin(nowMs: Long) {
        if (activeCount == 0) {
            minHoldUntilMs = nowMs + minVisibleMs
        }
        activeCount++
        safetyDeadlineMs = nowMs + safetyTimeoutMs
    }

    fun end(nowMs: Long) {
        if (activeCount > 0) {
            activeCount--
        }
        if (activeCount == 0) {
            safetyDeadlineMs = 0L
        }
    }

    /** Immediate hide (pause/stop/lock/revoke/toggle off): clears counter and bypasses minVisibleMs. */
    fun hideImmediately() {
        activeCount = 0
        minHoldUntilMs = 0L
        safetyDeadlineMs = 0L
    }

    /** Enforces safety timeout if an end() call was missed. */
    fun tick(nowMs: Long) {
        if (activeCount > 0 && safetyDeadlineMs > 0L && nowMs >= safetyDeadlineMs) {
            activeCount = 0
            safetyDeadlineMs = 0L
        }
    }

    fun isActive(nowMs: Long): Boolean {
        tick(nowMs)
        return activeCount > 0 || nowMs < minHoldUntilMs
    }

    fun nextWakeDelayMs(nowMs: Long): Long? {
        tick(nowMs)
        val candidates = mutableListOf<Long>()
        if (activeCount > 0 && safetyDeadlineMs > nowMs) {
            candidates.add(safetyDeadlineMs - nowMs)
        }
        if (activeCount == 0 && minHoldUntilMs > nowMs) {
            candidates.add(minHoldUntilMs - nowMs)
        }
        return candidates.minOrNull()
    }
}

/**
 * The glow frame is this app's own TYPE_ACCESSIBILITY_OVERLAY window, exactly
 * like the pulse orb and the control indicator, so WindowPolicy already lets
 * it through when [allowOwnIndicator] is on. This helper is the single place
 * that decides that allowance, so screenshot/control checks stay consistent:
 * the frame may be present only when the user has it enabled.
 */
object GlowGate {
    fun allowOwnOverlay(indicatorOn: Boolean, orbOn: Boolean, glowOn: Boolean): Boolean =
        indicatorOn || orbOn || glowOn
}
