package com.amnabd.nabdphone

import com.amnabd.nabdphone.commands.Anchor
import com.amnabd.nabdphone.commands.CommandExecutor
import com.amnabd.nabdphone.commands.CommandMap
import com.amnabd.nabdphone.commands.CommandOperation
import com.amnabd.nabdphone.commands.CommandType
import com.amnabd.nabdphone.commands.ScreenDef
import com.amnabd.nabdphone.commands.Step
import com.amnabd.nabdphone.commands.StepKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ScreenWakeSignalTest {

    @Test
    fun awaitWakeReturnsImmediatelyOnLostWakeupBetweenSeqAndAwait() {
        val signal = ScreenWakeSignal()
        val seqBefore = signal.currentSeq()
        // Event arrives before awaitWake is entered (lost-wakeup scenario)
        signal.notifyWake()
        val t0 = System.nanoTime()
        val woken = signal.awaitWake(seqBefore, timeoutMs = 2_000L)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue(woken)
        assertTrue("expected immediate return, took ${elapsedMs}ms", elapsedMs < 100L)
    }

    @Test
    fun awaitWakeWakesImmediatelyOnStopEpochBump() {
        val signal = ScreenWakeSignal()
        val tracker = ControlStopEpoch()
        val entry = tracker.current()
        val seqBefore = signal.currentSeq()
        val wokenRef = java.util.concurrent.atomic.AtomicBoolean(false)
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)

        val t = Thread {
            started.countDown()
            wokenRef.set(signal.awaitWake(seqBefore, timeoutMs = 5_000L, stopEpochTracker = tracker, entryEpoch = entry))
            done.countDown()
        }
        t.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        Thread.sleep(20)

        val stopStartNs = System.nanoTime()
        tracker.bump()
        signal.notifyWake()
        assertTrue(done.await(1, TimeUnit.SECONDS))
        val elapsedMs = (System.nanoTime() - stopStartNs) / 1_000_000L

        assertTrue(wokenRef.get())
        assertTrue("expected immediate wake on stop, took ${elapsedMs}ms", elapsedMs < 200L)
    }

    @Test
    fun commandExecutorWaitForScreenSettlesImmediatelyOnEventAndRespectsStopEpoch() {
        val signal = ScreenWakeSignal()
        val tracker = ControlStopEpoch()
        val pkg = "com.example.app"
        val map = CommandMap(
            packageName = pkg,
            minVersionCode = null,
            maxVersionCode = null,
            screens = mapOf(
                "home" to ScreenDef("home", listOf(Anchor("id/home", emptyList()))),
                "done" to ScreenDef("done", listOf(Anchor("id/done", emptyList())))
            ),
            operations = mapOf(
                "go" to CommandOperation(
                    id = "go",
                    descriptionAr = "انتقال",
                    type = CommandType.NAV,
                    requiresApproval = false,
                    params = emptyList(),
                    steps = listOf(
                        Step(StepKind.CLICK, screen = "home", target = "id/go", expectedScreen = "done", timeoutMs = 2000)
                    )
                )
            )
        )
        val homeScreen = ScreenSnapshot(
            pkg,
            listOf(
                UiNode(0, -1, "h0", "Frame", "id/home", null, null, false, false, false, false, false, true, true, 0, 0, 100, 100),
                UiNode(1, 0, "h1", "Button", "id/go", "Go", null, true, false, false, false, false, true, true, 0, 0, 100, 100)
            ),
            1080, 1920, false
        )
        val doneScreen = ScreenSnapshot(
            pkg,
            listOf(
                UiNode(0, -1, "d0", "Frame", "id/done", null, null, false, false, false, false, false, true, true, 0, 0, 100, 100)
            ),
            1080, 1920, false
        )

        var clicked = false
        val driver = object : FakeDriver(homeScreen) {
            override fun snapshot(): ScreenSnapshot? = if (clicked) doneScreen else homeScreen
            override fun click(node: UiNode): String? {
                clicked = true
                // Event fires immediately after click (before waitForScreen checks)
                signal.notifyWake()
                return null
            }
            override fun wakeSeq(): Long = signal.currentSeq()
            override fun awaitWake(afterSeq: Long, timeoutMs: Long, stopEpochTracker: ControlStopEpoch?, entryEpoch: Long?): Boolean =
                signal.awaitWake(afterSeq, timeoutMs, stopEpochTracker, entryEpoch)
        }
        val exec = CommandExecutor(
            driver = driver,
            policy = { null },
            extraSensitive = emptyList(),
            approve = { null },
            strictness = { ApprovalStrictness.SAFE_AUTO },
            clock = System::currentTimeMillis,
            pollIntervalMs = 250L,
            stopEpochTracker = tracker
        )
        val t0 = System.nanoTime()
        val res = exec.run(map, "go", emptyMap())
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue(res.status, res.ok)
        assertEquals("completed", res.status)
        assertTrue("expected immediate settle without 250ms poll, took ${elapsedMs}ms", elapsedMs < 150L)

        // Separate wake signal does not touch WindowRevision
        val rev = WindowRevision()
        val revBefore = rev.get()
        signal.notifyWake()
        assertEquals(revBefore, rev.get())
    }
}
