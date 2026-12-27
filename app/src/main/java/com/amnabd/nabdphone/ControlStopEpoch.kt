package com.amnabd.nabdphone

import java.util.concurrent.atomic.AtomicLong

/**
 * Pure JVM stop-epoch tracker for explicit control stops.
 *
 * Every explicit stop transition (pause, control disable, notification / Quick Settings stop,
 * screen lock, timer expiry, revoke-all) bumps the epoch. A control request captures the epoch at
 * entry and refuses with [REASON_CONTROL_STOPPED] if the epoch changed while it was in flight, so
 * an in-flight request can never complete after a stop even if control is re-enabled immediately.
 * Real user touch does not affect this tracker.
 */
class ControlStopEpoch {
    private val epoch = AtomicLong(0)

    fun current(): Long = epoch.get()

    /** Records an explicit stop transition so any in-flight request rejects. */
    fun bump() {
        epoch.incrementAndGet()
    }

    /** Returns [REASON_CONTROL_STOPPED] when a stop occurred since [expectedEpoch], else null. */
    fun refusalIfChanged(expectedEpoch: Long?): String? =
        if (expectedEpoch != null && epoch.get() != expectedEpoch) REASON_CONTROL_STOPPED else null

    companion object {
        const val REASON_CONTROL_STOPPED = "control_stopped"

        /** Bumps [tracker] when a preference change pauses the bridge or disables control. */
        fun applyPreferenceChange(
            key: String?,
            paused: Boolean,
            controlEnabled: Boolean,
            tracker: ControlStopEpoch
        ) {
            when (key) {
                Prefs.KEY_PAUSE -> if (paused) tracker.bump()
                Prefs.KEY_CONTROL_ENABLED -> if (!controlEnabled) tracker.bump()
                null -> if (paused || !controlEnabled) tracker.bump()
            }
        }
    }
}
