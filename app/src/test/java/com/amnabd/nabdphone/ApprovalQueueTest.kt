package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test
import kotlin.concurrent.thread

class ApprovalQueueTest {
    private var now = 1_000_000L
    private fun queue(max: Int = 1) = ApprovalQueue({ now }, 60_000, max)
    private fun ApprovalQueue.add(summary: String = "open https://example.com"): ApprovalRequest =
        (submit("Claude", "phone_open_url", "-", summary) as Submit.Queued).request

    @Test fun requestCarriesItsDetailsAndA60SecondDeadline() {
        val r = queue().add()
        assertEquals("Claude", r.clientName)
        assertEquals("phone_open_url", r.tool)
        assertEquals(now + 60_000, r.expiresAtMs)
        assertTrue(r.requestId.isNotEmpty())
    }

    @Test fun summaryIsCutAndStripped() {
        val r = (queue().submit("c\nl", "t", "a", "x".repeat(5000) + "\u0000\n") as Submit.Queued).request
        assertEquals(ApprovalQueue.MAX_SUMMARY, r.summary.length)
        assertEquals("cl", r.clientName)
        assertFalse(r.summary.any { it.isISOControl() })
    }

    @Test fun explicitApproveAndDeny() {
        val q = queue(2)
        val a = q.add(); val b = q.add()
        assertTrue(q.decide(a.requestId, true))
        assertTrue(q.decide(b.requestId, false))
        assertEquals(ApprovalOutcome.APPROVED, q.await(a.requestId))
        assertEquals(ApprovalOutcome.DENIED, q.await(b.requestId))
        assertEquals("approval_denied", ApprovalOutcome.DENIED.reason)
    }

    @Test fun aRequestExpiresAfter60Seconds() {
        val q = queue(); val r = q.add()
        now += 59_999
        assertEquals(1, q.pending().size)
        now += 1
        assertTrue(q.pending().isEmpty())
        assertEquals(ApprovalOutcome.TIMEOUT, q.await(r.requestId))
        assertEquals("approval_timeout", ApprovalOutcome.TIMEOUT.reason)
    }

    @Test fun anExpiredRequestCannotBeApprovedLate() {
        val q = queue(); val r = q.add()
        now += 61_000
        assertFalse(q.decide(r.requestId, true))
        assertEquals(ApprovalOutcome.TIMEOUT, q.await(r.requestId))
    }

    @Test fun aDecisionCanOnlyBeMadeOnce() {
        val q = queue(); val r = q.add()
        assertTrue(q.decide(r.requestId, false))
        assertFalse(q.decide(r.requestId, true))
        assertEquals(ApprovalOutcome.DENIED, q.await(r.requestId))
    }

    @Test fun unknownIdsAreIgnored() {
        assertFalse(queue().decide("nope", true))
    }

    @Test fun floodIsRefusedWhileOneIsWaiting() {
        val q = queue(1)
        q.add()
        assertEquals(Submit.Flood, q.submit("c", "t", "a", "s"))
        assertEquals(Submit.Flood, q.submit("c", "t", "a", "s"))
    }

    @Test fun theCapIsConfigurable() {
        val q = queue(3)
        repeat(3) { q.add() }
        assertEquals(Submit.Flood, q.submit("c", "t", "a", "s"))
    }

    @Test fun aSlotFreesUpAfterADecisionOrExpiry() {
        val q = queue(1)
        val r = q.add()
        q.decide(r.requestId, true)
        assertTrue(q.submit("c", "t", "a", "s") is Submit.Queued)
        now += 61_000
        assertTrue(q.submit("c", "t", "a", "s") is Submit.Queued)
    }

    @Test fun cancelAllEndsEveryPendingRequest() {
        val q = queue(3)
        val a = q.add(); val b = q.add()
        assertEquals(2, q.cancelAll())
        assertEquals(ApprovalOutcome.CANCELLED, q.await(a.requestId))
        assertEquals(ApprovalOutcome.CANCELLED, q.await(b.requestId))
        assertTrue(q.pending().isEmpty())
        assertFalse(q.decide(a.requestId, true))
    }

    @Test fun aWaiterIsReleasedWhenAnotherThreadCancels() {
        val q = queue(); val r = q.add()
        var result: ApprovalOutcome? = null
        val t = thread { result = q.await(r.requestId) }
        Thread.sleep(150)
        q.cancelAll() // Pause or Revoke All
        t.join(3000)
        assertEquals(ApprovalOutcome.CANCELLED, result)
    }

    @Test fun aWaiterIsReleasedWhenAnotherThreadApproves() {
        val q = queue(); val r = q.add()
        var result: ApprovalOutcome? = null
        val t = thread { result = q.await(r.requestId) }
        Thread.sleep(150)
        q.decide(r.requestId, true)
        t.join(3000)
        assertEquals(ApprovalOutcome.APPROVED, result)
    }

    @Test fun pauseCancelsThroughTheShouldCancelHook() {
        val q = queue(); val r = q.add()
        var paused = false
        var result: ApprovalOutcome? = null
        val t = thread { result = q.await(r.requestId) { paused } }
        Thread.sleep(150)
        paused = true
        t.join(3000)
        assertEquals(ApprovalOutcome.CANCELLED, result)
    }

    @Test fun thereIsNoWayToApproveWithoutDecide() {
        // The queue API has exactly one approving entry point and it needs the request id the person is shown.
        val q = queue(); val r = q.add()
        assertTrue(q.pending().single().requestId == r.requestId)
        assertEquals(ApprovalOutcome.TIMEOUT, run { now += 61_000; q.await(r.requestId) })
    }

    @Test fun windowChangeCancelsPendingApprovalWithWindowChangedReason() {
        val q = queue(2)
        val r = q.add("click button")
        var result: ApprovalOutcome? = null
        val t = thread { result = q.await(r.requestId) }
        Thread.sleep(150)
        assertEquals(1, q.cancelForWindowChange())
        t.join(3000)
        assertEquals(ApprovalOutcome.WINDOW_CHANGED, result)
        assertEquals("window_changed", result?.reason)
        assertTrue(q.pending().isEmpty())
        assertFalse(q.decide(r.requestId, true))
    }

    @Test fun foregroundSwitchOrRotationInvalidatesPendingApprovalWhileOrbOverlayDoesNot() {
        val q = queue()
        val tracker = WindowChangeTracker()
        val appA = WindowModel(WindowPolicy.TYPE_APPLICATION, "com.example.notes", isFocused = true, isActive = true, id = 1)
        tracker.seed("com.example.notes", listOf(appA), orientation = 1, rotation = 0)

        val r1 = q.add("click Send")
        val orb = WindowModel(WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY, ReadPolicy.SELF_PACKAGE, isFocused = false, isActive = false, id = 2)
        val orbEffect = tracker.onAccessibilityEvent(WindowChangeTracker.EVENT_WINDOWS_CHANGED, null, "com.example.notes", listOf(appA, orb))
        if (orbEffect.cancelApproval) q.cancelForWindowChange()
        assertEquals(1, q.pending().size)

        // Foreground switch cancels r1 fail-closed with window_changed.
        val appB = WindowModel(WindowPolicy.TYPE_APPLICATION, "com.example.other", isFocused = true, isActive = true, id = 3)
        val switchEffect = tracker.onAccessibilityEvent(WindowChangeTracker.EVENT_WINDOW_STATE_CHANGED, "com.example.other", "com.example.other", listOf(appB))
        if (switchEffect.cancelApproval) q.cancelForWindowChange()
        assertEquals(ApprovalOutcome.WINDOW_CHANGED, q.await(r1.requestId))

        // Rotation cancels r2 fail-closed with window_changed.
        val r2 = q.add("click Delete")
        val rotEffect = tracker.onConfigurationChanged(orientation = 2, rotation = 1)
        if (rotEffect.cancelApproval) q.cancelForWindowChange()
        assertEquals(ApprovalOutcome.WINDOW_CHANGED, q.await(r2.requestId))
    }
}