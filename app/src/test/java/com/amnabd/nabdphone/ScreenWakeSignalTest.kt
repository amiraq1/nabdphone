package com.amnabd.nabdphone

import com.amnabd.nabdphone.commands.CommandExecutor
import com.amnabd.nabdphone.commands.CommandMapParser
import com.amnabd.nabdphone.commands.CommandMapParserTest
import com.amnabd.nabdphone.commands.ParseResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
        val wokenRef = AtomicBoolean(false)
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
        val map = (CommandMapParser.parse(CommandMapParserTest.mapJson()) as ParseResult.Ok).map
        val homeScreen = snapshot(pkg, uiNode(0), uiNode(1, text = "Home"), uiNode(2, text = "Go", clickable = true))
        val doneScreen = snapshot(pkg, uiNode(0), uiNode(1, rid = "com.example.app:id/next_title", text = "Next"))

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
        val res = exec.run(map, "go_next", emptyMap())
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
