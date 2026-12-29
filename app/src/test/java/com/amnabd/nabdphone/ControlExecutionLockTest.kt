package com.amnabd.nabdphone

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ControlExecutionLockTest {

    @Test
    fun concurrentCallersAreSerialized() {
        val lock = ControlExecutionLock()
        val active = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val latch = CountDownLatch(4)

        repeat(4) {
            Thread {
                try {
                    lock.withLock(onStopped = { }) {
                        val cur = active.incrementAndGet()
                        maxConcurrent.updateAndGet { prev -> maxOf(prev, cur) }
                        Thread.sleep(15)
                        active.decrementAndGet()
                    }
                } finally {
                    latch.countDown()
                }
            }.start()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(1, maxConcurrent.get())
    }

    @Test
    fun queuedCallerAbortsImmediatelyWhenStopEpochBumpsWithoutStopBlocking() {
        val lock = ControlExecutionLock()
        val tracker = ControlStopEpoch()
        val holderEntered = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val queuedExecuted = AtomicBoolean(false)
        val queuedResult = java.util.concurrent.atomic.AtomicReference<String>()

        val holder = Thread {
            lock.withLock(stopEpochTracker = tracker, onStopped = { "stopped" }) {
                holderEntered.countDown()
                releaseHolder.await(5, TimeUnit.SECONDS)
                "ok"
            }
        }
        holder.start()
        assertTrue(holderEntered.await(2, TimeUnit.SECONDS))

        val entryEpoch = tracker.current()
        val queued = Thread {
            val res = lock.withLock(
                stopEpochTracker = tracker,
                entryEpoch = entryEpoch,
                onStopped = { ControlStopEpoch.REASON_CONTROL_STOPPED }
            ) {
                queuedExecuted.set(true)
                "executed"
            }
            queuedResult.set(res)
        }
        queued.start()
        // Give queued thread a moment to block on lock.lock()
        Thread.sleep(30)

        // Stop/cancel must NEVER wait on ControlExecutionLock
        val stopStartNs = System.nanoTime()
        tracker.bump()
        val stopElapsedMs = (System.nanoTime() - stopStartNs) / 1_000_000
        assertTrue("stop bump must not block on execution lock", stopElapsedMs < 50)

        releaseHolder.countDown()
        holder.join(2000)
        queued.join(2000)

        assertFalse("queued command must not execute after stop", queuedExecuted.get())
        assertEquals(ControlStopEpoch.REASON_CONTROL_STOPPED, queuedResult.get())
    }

    @Test
    fun phoneWaitDoesNotHoldLockWhileSleepingAndAbortsOnStop() {
        val lock = ControlExecutionLock()
        val tracker = ControlStopEpoch()
        val sleepStarted = CountDownLatch(1)
        val lockCheckedDuringSleep = CountDownLatch(1)
        val lockWasFreeDuringSleep = AtomicBoolean(false)

        val driver = object : FakeDriver(
            ScreenSnapshot("com.example.app", 1, false, 1080, 1920, emptyList())
        ) {
            override fun sleep(ms: Long) {
                // Must NOT hold ControlExecutionLock while sleeping
                assertFalse(lock.isHeldByCurrentThread())
                sleepStarted.countDown()
                assertTrue(lockCheckedDuringSleep.await(2, TimeUnit.SECONDS))
            }
        }

        val env = ControlEnv(
            driver = driver,
            policy = { null },
            extraSensitive = emptyList(),
            approve = { _, _, _ -> null },
            strictness = { ApprovalStrictness.SAFE_AUTO },
            stopEpochTracker = tracker,
            executionLock = lock
        )

        val outcomeRef = java.util.concurrent.atomic.AtomicReference<ToolOutcome>()
        val waitThread = Thread {
            outcomeRef.set(ControlTools.run("phone_wait", JSONObject().put("ms", 300), env))
        }
        waitThread.start()

        assertTrue(sleepStarted.await(2, TimeUnit.SECONDS))
        // Another caller can acquire the lock immediately while phone_wait is sleeping
        lock.withLock(onStopped = {}) {
            lockWasFreeDuringSleep.set(true)
        }
        // Trigger stop while phone_wait is sleeping
        tracker.bump()
        lockCheckedDuringSleep.countDown()
        waitThread.join(2000)

        assertTrue(lockWasFreeDuringSleep.get())
        val outcome = outcomeRef.get()
        assertTrue(outcome.isError)
        assertTrue(outcome.text.contains(ControlStopEpoch.REASON_CONTROL_STOPPED))
    }
}
