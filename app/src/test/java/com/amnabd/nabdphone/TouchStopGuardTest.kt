package com.amnabd.nabdphone

import com.amnabd.nabdphone.commands.CommandExecutor
import com.amnabd.nabdphone.commands.CommandMapParser
import com.amnabd.nabdphone.commands.CommandMapParserTest
import com.amnabd.nabdphone.commands.ParseResult
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test

class TouchStopGuardTest {
    private val app = "com.example.app"

    private fun twoStepMap(): com.amnabd.nabdphone.commands.CommandMap {
        val ops = """{"id":"two_step","description_ar":"خطوتان","type":"NAV",
            "steps":[
              {"action":"tap","screen":"home","element":"go"},
              {"action":"wait","ms":500},
              {"action":"tap","screen":"home","element":"go"}
            ]}"""
        return (CommandMapParser.parse(CommandMapParserTest.mapJson(ops = ops)) as ParseResult.Ok).map
    }

    @Test
    fun realTouchDuringPlanCancelsGestureStopsImmediatelyAndNeverAutoResumes() {
        val home = snapshot(app, uiNode(0), uiNode(1, text = "Home"), uiNode(2, text = "Go", clickable = true))
        val d = FakeDriver(home)
        val logged = mutableListOf<String>()
        val guard = TouchStopGuard(
            isMonitoringAvailable = { true },
            onCancelGesture = { d.cancelGesture() },
            onStopLogged = { logged.add(it) }
        )
        d.onAction = { action ->
            if (action == "click:2") {
                // Real user touch happens during the first step's gesture.
                guard.onRealUserTouch()
            }
        }
        val exec = CommandExecutor(
            d, { null }, emptyList(), { null },
            strictness = { ApprovalStrictness.SAFE_AUTO },
            clock = { d.now },
            touchGuard = guard
        )

        val r = exec.run(twoStepMap(), "two_step", emptyMap())
        assertFalse(r.ok)
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, r.status)
        assertEquals(0, r.stepsCompleted)
        assertEquals(0, r.stoppedAtStep)
        assertEquals(1, d.gestureCancelledCount)
        assertEquals(listOf("click:2"), d.actions)
        assertEquals(0L, d.now)
        assertTrue(guard.isHalted())
        assertEquals(listOf("user_touch"), logged)

        // Log entry contains no typed text or parameters.
        val arr = OperationLogFormat.append(JSONArray(), "phone_run_command", "c1", r.logResult(), 1000L)
        val entryResult = arr.getJSONObject(0).getString("result")
        assertEquals("cmd:two_step:NAV:steps=0/3:user_touch", entryResult)

        // Must NOT auto-resume on subsequent attempts.
        val retry = exec.run(twoStepMap(), "two_step", emptyMap())
        assertFalse(retry.ok)
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, retry.status)
        assertEquals(1, d.actions.size)

        val clickRetry = ControlTools.run(
            "phone_click",
            JSONObject().put("text", "Go"),
            controlEnv(d, touchGuard = guard)
        )
        assertTrue(clickRetry.isError)
        assertTrue(clickRetry.text.contains(TouchStopGuard.REASON_USER_TOUCH))

        // Explicit resume restores control.
        d.onAction = {}
        guard.resume()
        assertFalse(guard.isHalted())
        val afterResume = ControlTools.run(
            "phone_click",
            JSONObject().put("text", "Go"),
            controlEnv(d, touchGuard = guard)
        )
        assertFalse(afterResume.text, afterResume.isError)
        assertEquals(2, d.actions.size)
    }

    @Test
    fun realTouchDuringPendingApprovalNeverApprovesAndStopsPlan() {
        var now = 1_000L
        val queue = ApprovalQueue({ now }, ttlMs = 60_000, maxPending = 1)
        val home = snapshot(app, uiNode(0), uiNode(1, text = "Home"), uiNode(2, text = "Delete", clickable = true))
        val d = FakeDriver(home)
        val guard = TouchStopGuard(
            isMonitoringAvailable = { true },
            onCancelGesture = { d.cancelGesture() },
            approvalQueue = queue
        )
        val actOp = """{"id":"send_msg","description_ar":"إرسال","type":"ACT","params":["body"],
            "steps":[{"action":"tap","screen":"home","element":"go"}]}"""
        val map = (CommandMapParser.parse(CommandMapParserTest.mapJson(ops = actOp)) as ParseResult.Ok).map

        var observedOutcome: ApprovalOutcome? = null
        val exec = CommandExecutor(
            d, { null }, emptyList(),
            approve = { summary ->
                val req = (queue.submit("client", "phone_run_command", app, summary) as Submit.Queued).request
                // Simulate real user touch while the approval card is pending.
                val t = Thread {
                    Thread.sleep(20)
                    guard.onRealUserTouch()
                }
                t.start()
                val outcome = queue.await(req.requestId)
                observedOutcome = outcome
                t.join()
                // Even if someone tried to approve afterwards, it cannot become APPROVED.
                assertFalse(queue.decide(req.requestId, true))
                outcome.reason
            },
            strictness = { ApprovalStrictness.STRICT },
            clock = { now },
            touchGuard = guard
        )

        val r = exec.run(map, "send_msg", mapOf("body" to "secret_param_never_logged"))
        assertFalse(r.ok)
        assertEquals(ApprovalOutcome.USER_TOUCH, observedOutcome)
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, r.status)
        assertTrue(d.actions.isEmpty())
        assertFalse(queue.hasPending())
        assertFalse(r.logResult().contains("secret_param_never_logged"))
    }

    @Test
    fun unavailableTouchMonitorFailsClosedForPlanAndSingleAction() {
        val home = snapshot(app, uiNode(0), uiNode(1, text = "Home"), uiNode(2, text = "Go", clickable = true))
        val d = FakeDriver(home)
        val guard = TouchStopGuard(isMonitoringAvailable = { false })

        val exec = CommandExecutor(
            d, { null }, emptyList(), { null },
            strictness = { ApprovalStrictness.SAFE_AUTO },
            clock = { d.now },
            touchGuard = guard
        )
        val planRes = exec.run(twoStepMap(), "two_step", emptyMap())
        assertFalse(planRes.ok)
        assertEquals(TouchStopGuard.REASON_MONITOR_UNAVAILABLE, planRes.status)
        assertEquals(0, planRes.stepsCompleted)
        assertTrue(d.actions.isEmpty())

        val toolRes = ControlTools.run(
            "phone_click",
            JSONObject().put("text", "Go"),
            controlEnv(d, touchGuard = guard)
        )
        assertTrue(toolRes.isError)
        assertTrue(toolRes.text.contains(TouchStopGuard.REASON_MONITOR_UNAVAILABLE))
        assertEquals("refused:touch_monitor_unavailable", toolRes.logResult)
        assertTrue(d.actions.isEmpty())
        assertNull(guard.checkRefusal()?.takeIf { it == TouchStopGuard.REASON_USER_TOUCH })
    }

    @Test
    fun phoneWaitStopsEarlyOnRealUserTouchAndPolicyPriorityWins() {
        val home = snapshot(app, uiNode(0), uiNode(1, text = "Home"))
        val d = object : ControlDriver by FakeDriver(home) {
            var slept = 0L
            override fun sleep(ms: Long) { slept += ms }
        }
        val guard = TouchStopGuard(isMonitoringAvailable = { true })
        var sleepCalls = 0
        val chunkedDriver = object : ControlDriver by FakeDriver(home) {
            override fun sleep(ms: Long) {
                sleepCalls++
                if (sleepCalls == 1) guard.onRealUserTouch()
            }
        }
        val waitRes = ControlTools.run(
            "phone_wait",
            JSONObject().put("ms", 2000),
            controlEnv(chunkedDriver, touchGuard = guard)
        )
        assertTrue(waitRes.isError)
        assertTrue(waitRes.text.contains(TouchStopGuard.REASON_USER_TOUCH))
        assertEquals(1, sleepCalls)

        // Sensitive/self-app policy refusal takes priority over touchGuard refusal.
        val unavailableGuard = TouchStopGuard(isMonitoringAvailable = { false })
        val policyFirst = ControlTools.run(
            "phone_click",
            JSONObject().put("text", "Go"),
            controlEnv(d, policy = { "sensitive_app" }, touchGuard = unavailableGuard)
        )
        assertTrue(policyFirst.isError)
        assertTrue(policyFirst.text.contains("sensitive_app"))
    }

    @Test
    fun pendingApprovalTouchWithoutExplicitButtonCancelsEvenWhenSelfAppUiOpen() {
        val queue = ApprovalQueue({ 1_000L }, ttlMs = 60_000, maxPending = 1)
        val guard = TouchStopGuard(isMonitoringAvailable = { true }, approvalQueue = queue)
        val req = (queue.submit("c", "phone_click", app, "send") as Submit.Queued).request

        // User touches outside the Approve/Deny buttons -> card is still pending after grace window -> cancelled as user_touch.
        assertTrue(guard.onPendingApprovalTouchTimedOut(req.requestId))
        assertFalse(queue.hasPending())
        assertFalse(queue.isPending(req.requestId))
        assertEquals(ApprovalOutcome.USER_TOUCH, queue.await(req.requestId))
        assertTrue(guard.isHalted())
    }

    @Test
    fun expiredOrRemovedOldRequestDoesNotCancelNewRequestOnTimer() {
        var now = 1_000L
        val queue = ApprovalQueue({ now }, ttlMs = 1_000, maxPending = 1)
        val guard = TouchStopGuard(isMonitoringAvailable = { true }, approvalQueue = queue)

        val oldReq = (queue.submit("c", "phone_click", app, "old") as Submit.Queued).request
        assertTrue(queue.isPending(oldReq.requestId))
        // Old request expires and is consumed/removed by await().
        now += 2_000L
        assertEquals(ApprovalOutcome.TIMEOUT, queue.await(oldReq.requestId))
        assertFalse(queue.isPending(oldReq.requestId))

        // A new request arrives before the old timer fires.
        val newReq = (queue.submit("c", "phone_click", app, "new") as Submit.Queued).request
        assertTrue(queue.isPending(newReq.requestId))

        // Timer for oldReq fires: must return false, must NOT halt, and must NOT cancel newReq.
        assertFalse(guard.onPendingApprovalTouchTimedOut(oldReq.requestId))
        assertFalse(guard.isHalted())
        assertTrue(queue.isPending(newReq.requestId))
        assertEquals(1, queue.cancelAll())
        assertEquals(ApprovalOutcome.CANCELLED, queue.await(newReq.requestId))
    }

    @Test
    fun concurrentApprovalAndTimerDoNotAffectOtherRequests() {
        repeat(20) {
            val queue = ApprovalQueue({ 1_000L }, ttlMs = 60_000, maxPending = 1)
            val guard = TouchStopGuard(isMonitoringAvailable = { true }, approvalQueue = queue)

            val req1 = (queue.submit("c", "phone_click", app, "send1") as Submit.Queued).request
            val ready = CountDownLatch(2)
            val go = CountDownLatch(1)
            var req2Id: String? = null

            val approver = Thread {
                ready.countDown()
                go.await(2, TimeUnit.SECONDS)
                if (queue.decide(req1.requestId, true)) {
                    assertEquals(ApprovalOutcome.APPROVED, queue.await(req1.requestId))
                    val req2 = (queue.submit("c", "phone_click", app, "send2") as Submit.Queued).request
                    req2Id = req2.requestId
                }
            }
            val timer = Thread {
                ready.countDown()
                go.await(2, TimeUnit.SECONDS)
                guard.onPendingApprovalTouchTimedOut(req1.requestId)
            }

            approver.start()
            timer.start()
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            go.countDown()
            approver.join(2_000)
            timer.join(2_000)

            // Regardless of which thread won the race on req1, a newly submitted req2 must NEVER be cancelled by req1's timer.
            val id2 = req2Id
            if (id2 != null) {
                assertFalse(guard.isHalted())
                assertTrue(queue.isPending(id2))
                assertEquals(1, queue.cancelAll())
                assertEquals(ApprovalOutcome.CANCELLED, queue.await(id2))
            }
        }
    }
}
