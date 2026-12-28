package com.amnabd.nabdphone

import java.util.concurrent.CountDownLatch

/**
 * Serializes gesture registration+dispatch against control stop.
 *
 * A request captures the stop epoch at entry. [dispatch] re-checks that epoch
 * and sends the gesture while holding the same lock [cancelAll] takes, so a
 * stop either lands first (the gesture is never sent) or after the send
 * (the waiter is released and marked cancelled). There is no window where a
 * stop finds nothing registered yet the request still sends afterwards.
 */
internal class GestureGate(private val stopEpoch: ControlStopEpoch) {

    internal class Wait {
        val latch = CountDownLatch(1)
        @Volatile var completed = false
        @Volatile var cancelled = false
    }

    private val lock = Any()
    private val active = mutableSetOf<Wait>()

    /**
     * Registers a waiter and runs [send] atomically against [cancelAll].
     * Returns the waiter when [send] accepted the gesture, null when a stop
     * happened since [entryEpoch] or [send] refused it.
     */
    fun dispatch(entryEpoch: Long, send: (Wait) -> Boolean): Wait? {
        val wait = Wait()
        synchronized(lock) {
            if (stopEpoch.refusalIfChanged(entryEpoch) != null) return null
            active.add(wait)
            val accepted = try {
                send(wait)
            } catch (e: Exception) {
                active.remove(wait)
                throw e
            }
            if (!accepted) {
                active.remove(wait)
                return null
            }
        }
        return wait
    }

    fun release(wait: Wait) {
        synchronized(lock) { active.remove(wait) }
    }

    /** Marks every registered waiter cancelled and releases it. */
    fun cancelAll() {
        synchronized(lock) { cancelLocked() }
    }

    /**
     * Records a control stop and cancels waiters atomically against [dispatch]:
     * the epoch bump cannot land between dispatch's epoch check and its send,
     * because both hold the same lock. Either the stop completes first and the
     * gesture is refused, or the send completes first and its waiter is cancelled.
     */
    fun stop() {
        synchronized(lock) {
            stopEpoch.bump()
            cancelLocked()
        }
    }

    private fun cancelLocked() {
        active.forEach {
            it.cancelled = true
            it.latch.countDown()
        }
    }
}
