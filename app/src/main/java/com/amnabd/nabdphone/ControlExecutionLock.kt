package com.amnabd.nabdphone

import java.util.concurrent.locks.ReentrantLock

/**
 * Process-wide serialization lock shared across local (LocalServer) and remote
 * (AppChannelServer) worker threads for mutating control commands and `phone_get_tree`
 * (which updates [InteractiveSnapshotStore] refs).
 *
 * Stop/cancel transitions NEVER acquire this lock. Queued callers check [ControlStopEpoch]
 * immediately before AND immediately after acquiring the lock so any stop transition while
 * waiting aborts with `control_stopped` without executing the command.
 *
 * `phone_wait` must NOT hold this lock while sleeping/awaiting events, and truly stateless
 * reads (`phone_status`, `phone_list_commands`) remain non-blocking.
 */
class ControlExecutionLock {
    private val lock = ReentrantLock(true)

    fun <T> withLock(
        stopEpochTracker: ControlStopEpoch? = null,
        entryEpoch: Long? = stopEpochTracker?.current(),
        onStopped: () -> T,
        block: () -> T
    ): T {
        if (stopEpochTracker?.refusalIfChanged(entryEpoch) != null) return onStopped()
        lock.lock()
        return try {
            if (stopEpochTracker?.refusalIfChanged(entryEpoch) != null) return onStopped()
            block()
        } finally {
            lock.unlock()
        }
    }

    internal fun isHeldByCurrentThread(): Boolean = lock.isHeldByCurrentThread
}
