package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Screenshot processing must leave the main thread without weakening the policy checks:
 * processing runs on the pipeline's single background thread, the final window/policy
 * check and delivery run through the main poster, and every path (success, failure,
 * window change, queue full, timeout, service stop) delivers exactly one result and
 * cleans up the frame. Orb suppression is reference-counted: the orb resumes only after
 * the last active capture ends, never into another capture's frame.
 */
class ScreenshotPipelineTest {

    private class Harness(queueCapacity: Int = 1) {
        val mainQueue = ConcurrentLinkedQueue<() -> Unit>()
        val timeouts = CopyOnWriteArrayList<Pair<Long, () -> Unit>>()
        val resumes = AtomicInteger(0)
        val suppressions = AtomicInteger(0)
        val orbHidden = AtomicBoolean(false)
        val pipeline = ScreenshotPipeline(
            ScreenshotPipeline.singleThreadExecutor(queueCapacity),
            { block -> mainQueue.add(block) },
            { delayMs, action ->
                val entry = delayMs to action
                timeouts.add(entry)
                ({ timeouts.remove(entry); Unit })
            }
        )

        fun request(results: MutableList<String>): ScreenshotPipeline.Request {
            val request = pipeline.newRequest(
                timeoutMs = 20_000,
                frameTimeoutMs = 7_500,
                onResult = { results.add(it) },
                resumeOrb = {
                    resumes.incrementAndGet()
                    orbHidden.set(false)
                },
                timeoutResult = "timeout",
                stoppedResult = "stopped"
            )
            request.acquireOrb {
                suppressions.incrementAndGet()
                orbHidden.set(true)
            }
            return request
        }

        fun pumpMain() {
            while (true) {
                val block = mainQueue.poll() ?: break
                block()
            }
        }

        fun awaitMainQueued() = awaitTrue("main queue") { mainQueue.isNotEmpty() }

        fun fireTimeout(index: Int) {
            timeouts[index].second()
        }

        fun fireTimeoutWithDelay(delayMs: Long, occurrence: Int = 0) {
            timeouts.filter { it.first == delayMs }[occurrence].second()
        }
    }

    @Test fun successProcessesOnBackgroundAndChecksOnMain() {
        val h = Harness()
        val results = CopyOnWriteArrayList<String>()
        val cleanups = AtomicInteger(0)
        val processThread = AtomicReference<String>()
        val checkThread = AtomicReference<String>()
        try {
            h.request(results).submitProcessing(
                process = {
                    processThread.set(Thread.currentThread().name)
                    "abc"
                },
                cleanupFrame = { cleanups.incrementAndGet() },
                finalCheck = {
                    checkThread.set(Thread.currentThread().name)
                    null
                },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            h.awaitMainQueued()
            val timeoutAction = h.timeouts[0].second
            // Nothing is delivered until the main-thread check runs.
            assertTrue(results.isEmpty())
            assertEquals("nabd-screenshot", processThread.get())
            assertNotEquals(Thread.currentThread().name, processThread.get())
            h.pumpMain()
            assertEquals(listOf("ok:abc"), results)
            assertEquals(Thread.currentThread().name, checkThread.get())
            assertEquals(1, cleanups.get())
            assertEquals(1, h.resumes.get())
            // A late timeout cannot deliver a second result.
            timeoutAction()
            assertEquals(listOf("ok:abc"), results)
        } finally {
            h.pipeline.stop()
        }
    }

    @Test fun processingFailureDeliversFailureAndCleansUp() {
        val h = Harness()
        val results = CopyOnWriteArrayList<String>()
        val cleanups = AtomicInteger(0)
        val checkRan = AtomicBoolean(false)
        try {
            h.request(results).submitProcessing(
                process = { throw IllegalStateException("compress failed") },
                cleanupFrame = { cleanups.incrementAndGet() },
                finalCheck = { checkRan.set(true); null },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            h.awaitMainQueued()
            h.pumpMain()
            assertEquals(listOf("failed"), results)
            assertFalse(checkRan.get())
            assertEquals(1, cleanups.get())
            assertEquals(1, h.resumes.get())
        } finally {
            h.pipeline.stop()
        }
    }

    @Test fun windowChangeDuringProcessingRefusesImage() {
        val h = Harness()
        val results = CopyOnWriteArrayList<String>()
        val cleanups = AtomicInteger(0)
        try {
            h.request(results).submitProcessing(
                process = { "abc" },
                cleanupFrame = { cleanups.incrementAndGet() },
                finalCheck = { "window_changed" },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            h.awaitMainQueued()
            h.pumpMain()
            assertEquals(listOf("window_changed"), results)
            assertEquals(1, cleanups.get())
            assertEquals(1, h.resumes.get())
        } finally {
            h.pipeline.stop()
        }
    }

    @Test fun queueFullRejectsWithBusyAndCleansUp() {
        val h = Harness(queueCapacity = 1)
        val firstResults = CopyOnWriteArrayList<String>()
        val secondResults = CopyOnWriteArrayList<String>()
        val thirdResults = CopyOnWriteArrayList<String>()
        val thirdCleanups = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            h.request(firstResults).submitProcessing(
                process = {
                    started.countDown()
                    try {
                        release.await(5, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        // Stop path; result is discarded either way.
                    }
                    "first"
                },
                cleanupFrame = {},
                finalCheck = { null },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            assertTrue(started.await(5, TimeUnit.SECONDS))
            // One waiting slot: this one queues.
            h.request(secondResults).submitProcessing(
                process = { "second" },
                cleanupFrame = {},
                finalCheck = { null },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            // Queue full: clear busy error, frame cleaned up, orb resumed.
            h.request(thirdResults).submitProcessing(
                process = { "third" },
                cleanupFrame = { thirdCleanups.incrementAndGet() },
                finalCheck = { null },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            assertEquals(listOf("busy"), thirdResults)
            assertEquals(1, thirdCleanups.get())
            // First and second captures are still active: orb stays hidden.
            assertEquals(0, h.resumes.get())
            assertTrue(h.orbHidden.get())
            release.countDown()
            awaitTrue("first and second complete") {
                h.pumpMain()
                firstResults.isNotEmpty() && secondResults.isNotEmpty()
            }
            assertEquals(listOf("ok:first"), firstResults)
            assertEquals(listOf("ok:second"), secondResults)
            // Resumed exactly once, after the last active capture ended.
            assertEquals(1, h.resumes.get())
            assertFalse(h.orbHidden.get())
        } finally {
            release.countDown()
            h.pipeline.stop()
        }
    }

    @Test fun serviceStopDuringProcessingRefusesAndDiscardsResult() {
        val h = Harness()
        val results = CopyOnWriteArrayList<String>()
        val cleanups = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            h.request(results).submitProcessing(
                process = {
                    started.countDown()
                    try {
                        release.await(5, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        // Interrupted by stop; result must be discarded.
                    }
                    "late"
                },
                cleanupFrame = { cleanups.incrementAndGet() },
                finalCheck = { null },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            assertTrue(started.await(5, TimeUnit.SECONDS))
            h.pipeline.stop()
            assertEquals(listOf("stopped"), results)
            assertEquals(1, h.resumes.get())
            release.countDown()
            awaitTrue("frame cleanup after stop") { cleanups.get() == 1 }
            h.awaitMainQueued()
            h.pumpMain()
            assertEquals(listOf("stopped"), results)
            assertEquals(1, h.resumes.get())
        } finally {
            release.countDown()
            h.pipeline.stop()
        }
    }

    @Test fun serviceStopBeforeFrameArrivesRefusesAndSkipsProcessing() {
        val h = Harness()
        val results = CopyOnWriteArrayList<String>()
        val cleanups = AtomicInteger(0)
        val processRan = AtomicBoolean(false)
        try {
            val request = h.request(results)
            h.pipeline.stop()
            assertEquals(listOf("stopped"), results)
            assertEquals(1, h.resumes.get())
            // A frame arriving after stop is cleaned up, never processed or delivered.
            request.submitProcessing(
                process = { processRan.set(true); "abc" },
                cleanupFrame = { cleanups.incrementAndGet() },
                finalCheck = { null },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            assertFalse(processRan.get())
            assertEquals(1, cleanups.get())
            assertEquals(listOf("stopped"), results)
        } finally {
            h.pipeline.stop()
        }
    }

    @Test fun timeoutWhileQueuedCancelsAndCleansUp() {
        val h = Harness(queueCapacity = 1)
        val firstResults = CopyOnWriteArrayList<String>()
        val secondResults = CopyOnWriteArrayList<String>()
        val secondCleanups = AtomicInteger(0)
        val secondRan = AtomicBoolean(false)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            h.request(firstResults).submitProcessing(
                process = {
                    started.countDown()
                    try {
                        release.await(5, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        // Stop path; result is discarded either way.
                    }
                    "first"
                },
                cleanupFrame = {},
                finalCheck = { null },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            assertTrue(started.await(5, TimeUnit.SECONDS))
            h.request(secondResults).submitProcessing(
                process = { secondRan.set(true); "second" },
                cleanupFrame = { secondCleanups.incrementAndGet() },
                finalCheck = { null },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            // Second request's total timeout fires while it is still queued.
            h.fireTimeoutWithDelay(20_000, occurrence = 1)
            assertEquals(listOf("timeout"), secondResults)
            assertEquals(1, secondCleanups.get())
            release.countDown()
            awaitTrue("first completes") {
                h.pumpMain()
                firstResults.isNotEmpty()
            }
            assertEquals(listOf("ok:first"), firstResults)
            assertFalse(secondRan.get())
            assertEquals(listOf("timeout"), secondResults)
        } finally {
            release.countDown()
            h.pipeline.stop()
        }
    }


    @Test fun orbStaysHiddenWhenFirstCaptureEndsWhileSecondWaitsForFrame() {
        val h = Harness()
        val firstResults = CopyOnWriteArrayList<String>()
        val secondResults = CopyOnWriteArrayList<String>()
        try {
            val first = h.request(firstResults)
            // Second capture has hidden the orb and is still waiting for its frame:
            // processing has not been submitted yet.
            val second = h.request(secondResults)
            assertTrue(h.orbHidden.get())
            first.submitProcessing(
                process = { "first" },
                cleanupFrame = {},
                finalCheck = { null },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            h.awaitMainQueued()
            h.pumpMain()
            assertEquals(listOf("ok:first"), firstResults)
            // First capture ending must not reveal the orb into the second frame.
            assertTrue(h.orbHidden.get())
            assertEquals(0, h.resumes.get())
            second.submitProcessing(
                process = { "second" },
                cleanupFrame = {},
                finalCheck = { null },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            h.awaitMainQueued()
            h.pumpMain()
            assertEquals(listOf("ok:second"), secondResults)
            assertFalse(h.orbHidden.get())
            assertEquals(1, h.resumes.get())
        } finally {
            h.pipeline.stop()
        }
    }

    @Test fun orbStaysHiddenWhenFirstCaptureTimesOutWhileSecondWaitsForFrame() {
        val h = Harness()
        val firstResults = CopyOnWriteArrayList<String>()
        val secondResults = CopyOnWriteArrayList<String>()
        try {
            h.request(firstResults)
            val second = h.request(secondResults)
            assertTrue(h.orbHidden.get())
            // First capture times out while the second is still waiting for its frame.
            h.fireTimeoutWithDelay(20_000, occurrence = 0)
            assertEquals(listOf("timeout"), firstResults)
            assertTrue(h.orbHidden.get())
            assertEquals(0, h.resumes.get())
            second.submitProcessing(
                process = { "second" },
                cleanupFrame = {},
                finalCheck = { null },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            h.awaitMainQueued()
            h.pumpMain()
            assertEquals(listOf("ok:second"), secondResults)
            assertFalse(h.orbHidden.get())
            assertEquals(1, h.resumes.get())
        } finally {
            h.pipeline.stop()
        }
    }


    @Test fun frameDelayedPastOrbSafetyWindowRefusesWithoutImage() {
        val h = Harness()
        val results = CopyOnWriteArrayList<String>()
        val cleanups = AtomicInteger(0)
        val processRan = AtomicBoolean(false)
        try {
            val request = h.request(results)
            assertTrue(h.orbHidden.get())
            // Frame has not arrived by the frame deadline (7.5s, ahead of the orb
            // controller's 8s safety reveal): refuse and return the orb instead of
            // letting the safety timeout reveal it into a still-awaited frame.
            h.fireTimeoutWithDelay(7_500)
            assertEquals(listOf("timeout"), results)
            assertFalse(h.orbHidden.get())
            assertEquals(1, h.resumes.get())
            // A frame arriving afterwards is cleaned up, never processed or returned.
            request.submitProcessing(
                process = { processRan.set(true); "abc" },
                cleanupFrame = { cleanups.incrementAndGet() },
                finalCheck = { null },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            assertFalse(processRan.get())
            assertEquals(1, cleanups.get())
            assertEquals(listOf("timeout"), results)
        } finally {
            h.pipeline.stop()
        }
    }

    @Test fun frameArrivingBeforeDeadlineIsUnaffectedByFrameTimeout() {
        val h = Harness()
        val results = CopyOnWriteArrayList<String>()
        try {
            val request = h.request(results)
            val frameTimeout = h.timeouts.first { it.first == 7_500L }.second
            request.submitProcessing(
                process = { "abc" },
                cleanupFrame = {},
                finalCheck = { null },
                successResult = { "ok:$it" },
                failureResult = "failed",
                busyResult = "busy"
            )
            // Frame already arrived: the frame deadline must not refuse the capture.
            frameTimeout()
            h.awaitMainQueued()
            h.pumpMain()
            assertEquals(listOf("ok:abc"), results)
            assertFalse(h.orbHidden.get())
            assertEquals(1, h.resumes.get())
        } finally {
            h.pipeline.stop()
        }
    }


    @Test fun orbRehiddenWhenSecondCaptureAcquiresAfterSafetyReveal() {
        val h = Harness()
        val firstResults = CopyOnWriteArrayList<String>()
        val secondResults = CopyOnWriteArrayList<String>()
        try {
            val first = h.request(firstResults)
            assertTrue(h.orbHidden.get())
            assertEquals(1, h.suppressions.get())
            // First capture's processing outlasts the orb controller's 8s safety
            // timeout, which reveals the orb while the holder count is still 1.
            h.orbHidden.set(false)
            // Second capture acquires with the counter already above zero: it must
            // hide the orb again, not only on the 0 -> 1 transition.
            val second = h.request(secondResults)
            assertEquals(2, h.suppressions.get())
            assertTrue(h.orbHidden.get())
            // First capture finishing must not reveal the orb into the second frame.
            first.fail("window_changed")
            assertEquals(listOf("window_changed"), firstResults)
            assertTrue(h.orbHidden.get())
            assertEquals(0, h.resumes.get())
            second.fail("window_changed")
            assertFalse(h.orbHidden.get())
            assertEquals(1, h.resumes.get())
        } finally {
            h.pipeline.stop()
        }
    }

    companion object {
        fun awaitTrue(what: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                if (condition()) return
                Thread.sleep(10)
            }
            fail("Timed out waiting for $what")
        }
    }
}
