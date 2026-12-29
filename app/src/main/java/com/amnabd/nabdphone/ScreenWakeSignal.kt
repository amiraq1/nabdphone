package com.amnabd.nabdphone

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/**
 * Event-driven wakeup signal for [PhoneAccessibilityService] screen/content changes and
 * explicit control stops.
 *
 * Kept strictly separate from [WindowRevision] so `TYPE_WINDOW_CONTENT_CHANGED` wakes
 * waiters without incrementing `windowRevision` (which would cause false `window_changed`
 * rejections on interactive/control actions).
 */
class ScreenWakeSignal(
    private val monotonicNanos: () -> Long = System::nanoTime
) {
    private val seq = AtomicLong(0)
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    fun currentSeq(): Long = seq.get()

    fun notifyWake() {
        seq.incrementAndGet()
        lock.lock()
        try {
            changed.signalAll()
        } finally {
            lock.unlock()
        }
    }

    /**
     * Waits up to [timeoutMs] until `seq > afterSeq` or [stopEpochTracker] changes from
     * [entryEpoch]. Returns true if woken by an event or stop, false on timeout.
     */
    fun awaitWake(
        afterSeq: Long,
        timeoutMs: Long,
        stopEpochTracker: ControlStopEpoch? = null,
        entryEpoch: Long? = null
    ): Boolean {
        if (seq.get() > afterSeq) return true
        if (stopEpochTracker?.refusalIfChanged(entryEpoch) != null) return true
        if (timeoutMs <= 0L) return false

        val deadlineNs = monotonicNanos() + timeoutMs * 1_000_000L
        lock.lock()
        try {
            while (seq.get() <= afterSeq) {
                if (stopEpochTracker?.refusalIfChanged(entryEpoch) != null) return true
                val remainingNs = deadlineNs - monotonicNanos()
                if (remainingNs <= 0L) return false
                try {
                    changed.await(remainingNs, TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return true
        } finally {
            lock.unlock()
        }
    }
}
