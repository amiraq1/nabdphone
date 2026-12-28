package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class ApprovalQueueTest {

    // Fake clock, also read by waiter threads.
    @Volatile
    private var now = 1_000_000L

    // ---- Submission ----

    @Test fun requestCarriesItsDetailsAndDeadline() {
        val request = queue().add()

        assertEquals("Claude", request.clientName)
        assertEquals("phone_open_url", request.tool)
        assertEquals(now + TIMEOUT_MS, request.expiresAtMs)
        assertTrue(request.requestId.isNotEmpty())
    }

    @Test fun longSummaryIsTruncated() {
        val request = queue().add("x".repeat(5_000))

        assertEquals(ApprovalQueue.MAX_SUMMARY, request.summary.length)
    }

    @Test fun controlCharactersAreStripped() {
        val submitted = queue().submit("c\nl", "t", "a", "a\u0000b\nc")
        val request = (submitted as Submit.Queued).request

        assertEquals("cl", request.clientName)
        assertFalse(request.summary.any { it.isISOControl() })
    }

    @Test fun floodIsRefusedWhileTheQueueIsFull() {
        val q = queue(max = 1)
        q.add()

        // Repeated attempts stay refused.
        repeat(2) { assertEquals(Submit.Flood, q.submitAny()) }
    }

    @Test fun capIsConfigurable() {
        val q = queue(max = 3)
        repeat(3) { q.add() }

        assertEquals(Submit.Flood, q.submitAny())
    }

    @Test fun slotFreesUpAfterDecisionOrExpiry() {
        val q = queue(max = 1)
        val request = q.add()

        assertTrue(q.decide(request.requestId, true))
        assertTrue(q.submitAny() is Submit.Queued)

        now += TIMEOUT_MS
        assertTrue(q.submitAny() is Submit.Queued)
    }

    // ---- Decisions ----

    @Test fun explicitApproveAndDeny() {
        val q = queue(max = 2)
        val first = q.add()
        val second = q.add()

        assertTrue(q.decide(first.requestId, true))
        assertTrue(q.decide(second.requestId, false))

        assertEquals(ApprovalOutcome.APPROVED, q.await(first.requestId))
        assertEquals(ApprovalOutcome.DENIED, q.await(second.requestId))
        assertEquals("approval_denied", ApprovalOutcome.DENIED.reason)
    }

    @Test fun decisionCanOnlyBeMadeOnce() {
        val q = queue()
        val request = q.add()

        assertTrue(q.decide(request.requestId, false))
        assertFalse(q.decide(request.requestId, true))
        assertEquals(ApprovalOutcome.DENIED, q.await(request.requestId))
    }

    @Test fun unknownIdIsIgnored() {
        assertFalse(queue().decide("nope", true))
    }

    // ---- Expiry ----

    @Test fun undecidedRequestExpiresExactlyAtTheDeadline() {
        val q = queue()
        val request = q.add()

        now += TIMEOUT_MS - 1
        assertEquals(request.requestId, q.pending().single().requestId)

        now += 1
        assertTrue(q.pending().isEmpty())
        assertEquals(ApprovalOutcome.TIMEOUT, q.await(request.requestId))
        assertEquals("approval_timeout", ApprovalOutcome.TIMEOUT.reason)
    }

    @Test fun expiredRequestCannotBeApprovedLate() {
        val q = queue()
        val request = q.add()
        now += TIMEOUT_MS + 1

        assertFalse(q.decide(request.requestId, true))
        assertEquals(ApprovalOutcome.TIMEOUT, q.await(request.requestId))
    }

    // ---- Cancellation and waiting ----

    @Test fun cancelAllEndsEveryPendingRequest() {
        val q = queue(max = 3)
        val first = q.add()
        val second = q.add()

        assertEquals(2, q.cancelAll())
        assertEquals(ApprovalOutcome.CANCELLED, q.await(first.requestId))
        assertEquals(ApprovalOutcome.CANCELLED, q.await(second.requestId))
        assertTrue(q.pending().isEmpty())
        assertFalse(q.decide(first.requestId, true))
    }

    @Test fun waiterIsReleasedByCancelAll() {
        val q = queue()
        val request = q.add()
        val waiter = startWaiter { q.await(request.requestId) }

        q.cancelAll() // Pause or Revoke All

        assertEquals(ApprovalOutcome.CANCELLED, waiter.outcome())
    }

    @Test fun waiterIsReleasedByApproval() {
        val q = queue()
        val request = q.add()
        val waiter = startWaiter { q.await(request.requestId) }

        assertTrue(q.decide(request.requestId, true))

        assertEquals(ApprovalOutcome.APPROVED, waiter.outcome())
    }

    @Test fun pauseCancelsThroughTheShouldCancelHook() {
        val q = queue()
        val request = q.add()
        val paused = AtomicBoolean(false)
        val waiter = startWaiter { q.await(request.requestId) { paused.get() } }

        paused.set(true)

        assertEquals(ApprovalOutcome.CANCELLED, waiter.outcome())
    }

    @Test fun windowChangeCancelsWithItsOwnReason() {
        val q = queue()
        val request = q.add("click button")
        val waiter = startWaiter { q.await(request.requestId) }

        assertEquals(1, q.cancelForWindowChange())

        assertEquals(ApprovalOutcome.WINDOW_CHANGED, waiter.outcome())
        assertEquals("window_changed", ApprovalOutcome.WINDOW_CHANGED.reason)
        assertTrue(q.pending().isEmpty())
        assertFalse(q.decide(request.requestId, true))
    }

    // ---- Which window changes invalidate an approval ----

    @Test fun orbOverlayDoesNotCancelApproval() {
        val orb = WindowModel(
            WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY,
            ReadPolicy.SELF_PACKAGE,
            isFocused = false,
            isActive = false,
            id = 2,
        )

        val effect = seededTracker().onAccessibilityEvent(
            WindowChangeTracker.EVENT_WINDOWS_CHANGED,
            null,
            NOTES,
            listOf(appWindow(NOTES, id = 1), orb),
        )

        assertFalse(effect.cancelApproval)
    }

    @Test fun foregroundSwitchCancelsApproval() {
        val effect = seededTracker().onAccessibilityEvent(
            WindowChangeTracker.EVENT_WINDOW_STATE_CHANGED,
            OTHER,
            OTHER,
            listOf(appWindow(OTHER, id = 3)),
        )

        assertTrue(effect.cancelApproval)
    }

    @Test fun rotationCancelsApproval() {
        val effect = seededTracker().onConfigurationChanged(orientation = 2, rotation = 1)

        assertTrue(effect.cancelApproval)
    }

    // ---- Helpers ----

    private fun queue(max: Int = 1) = ApprovalQueue({ now }, TIMEOUT_MS, max)

    private fun ApprovalQueue.add(summary: String = "open https://example.com"): ApprovalRequest =
        (submit("Claude", "phone_open_url", "-", summary) as Submit.Queued).request

    private fun ApprovalQueue.submitAny() = submit("c", "t", "a", "s")

    /** Runs [block] on a new thread and returns once that thread is actually waiting. */
    private fun startWaiter(block: () -> ApprovalOutcome?): FutureTask<ApprovalOutcome?> {
        val task = FutureTask(Callable { block() })
        val waiter = thread(isDaemon = true) { task.run() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (waiter.state != Thread.State.WAITING && waiter.state != Thread.State.TIMED_WAITING) {
            check(waiter.isAlive && System.nanoTime() < deadline) { "await() did not block" }
            Thread.yield()
        }
        return task
    }

    private fun FutureTask<ApprovalOutcome?>.outcome() = get(WAIT_SECONDS, TimeUnit.SECONDS)

    private fun appWindow(packageName: String, id: Int) = WindowModel(
        WindowPolicy.TYPE_APPLICATION,
        packageName,
        isFocused = true,
        isActive = true,
        id = id,
    )

    private fun seededTracker() = WindowChangeTracker().apply {
        seed(NOTES, listOf(appWindow(NOTES, id = 1)), orientation = 1, rotation = 0)
    }

    private companion object {
        const val TIMEOUT_MS = 60_000L
        const val WAIT_SECONDS = 3L
        const val NOTES = "com.example.notes"
        const val OTHER = "com.example.other"
    }
}
