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
        val home = snapshot(app, uiNode(0), uiNode(1, text = "Home"), uiNode(2, text = "Go", clickable = true))
        val d = FakeDriver(home)
        val guard = TouchStopGuard(
            isMonitoringAvailable = { true },
            onCancelGesture = { d.cancelGesture() },
            approvalQueue = queue
        )
        val actOp = """{"id":"send_msg","description_ar":"إرسال","type":"ACT","params":["body"],
            "steps":[{"action":"tap","screen":"home","element":"go"}]}"""
        val map = (CommandMapParser.parse(CommandMapParserTest.mapJson(ops = actOp)) as ParseResult.Ok).map

        val exec = CommandExecutor(
            d, { null }, emptyList(), { null },
            strictness = { ApprovalStrictness.STRICT },
            clock = { now },
            touchGuard = guard
        )
        val r = exec.run(map, "send_msg", mapOf("body" to "secret_param_never_logged"))
        assertTrue(r.ok)
        assertEquals(listOf("click:2"), d.actions)
        assertFalse(r.logResult().contains("secret_param_never_logged"))

        // If a pending approval card exists in ApprovalQueue, real user touch still cancels it and halts control.
        val req = (queue.submit("client", "phone_run_command", app, "send") as Submit.Queued).request
        val t = Thread {
            Thread.sleep(20)
            guard.onRealUserTouch()
        }
        t.start()
        val outcome = queue.await(req.requestId)
        t.join()
        assertEquals(ApprovalOutcome.USER_TOUCH, outcome)
        assertFalse(queue.decide(req.requestId, true))
        assertFalse(queue.hasPending())
        assertTrue(guard.isHalted())
        val afterTouch = exec.run(map, "send_msg", mapOf("body" to "secret_param_never_logged"))
        assertFalse(afterTouch.ok)
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, afterTouch.status)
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

    @Test
    fun idleTouchBetweenCommandsDoesNotHaltFutureControl() {
        val home = snapshot(app, uiNode(0), uiNode(1, text = "Home"), uiNode(2, text = "Go", clickable = true))
        val d = FakeDriver(home)
        val guard = TouchStopGuard(isMonitoringAvailable = { true })

        // User touches phone normally while no control command or pending approval is active.
        guard.onRealUserTouch()
        assertFalse(guard.isHalted())
        assertNull(guard.checkRefusal())

        val res = ControlTools.run("phone_click", JSONObject().put("text", "Go"), controlEnv(d, touchGuard = guard))
        assertFalse(res.text, res.isError)
        assertEquals(listOf("click:2"), d.actions)
    }

    @Test
    fun touchBeforeExecutionHaltsControlToolsAndCommandExecutor() {
        val home = snapshot(app, uiNode(0), uiNode(1, text = "Home"), uiNode(2, text = "Go", clickable = true))
        val d1 = FakeDriver(home)
        val guard1 = TouchStopGuard(isMonitoringAvailable = { true })
        val env1 = controlEnv(
            driver = d1,
            policy = {
                // Simulate user touch right after beginControl(), before action executes.
                guard1.onRealUserTouch()
                null
            },
            strictness = ApprovalStrictness.STRICT,
            touchGuard = guard1
        )
        val toolRes = ControlTools.run("phone_click", JSONObject().put("text", "Go"), env1)
        assertTrue(toolRes.isError)
        assertTrue(toolRes.text.contains(TouchStopGuard.REASON_USER_TOUCH))
        assertTrue(d1.actions.isEmpty())
        assertTrue(guard1.isHalted())

        val d2 = FakeDriver(home)
        val guard2 = TouchStopGuard(isMonitoringAvailable = { true })
        val exec = CommandExecutor(
            driver = d2,
            policy = {
                guard2.onRealUserTouch()
                null
            },
            extraSensitive = emptyList(),
            approve = { null },
            strictness = { ApprovalStrictness.STRICT },
            clock = { 1000L },
            touchGuard = guard2
        )
        val cmdRes = exec.run(twoStepMap(), "two_step", emptyMap())
        assertFalse(cmdRes.ok)
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, cmdRes.status)
        assertTrue(d2.actions.isEmpty())
        assertTrue(guard2.isHalted())
    }

    @Test
    fun approvingPendingRequestDuringActiveControlDoesNotHaltOnTimer() {
        val queue = ApprovalQueue({ 1_000L }, ttlMs = 60_000, maxPending = 1)
        val guard = TouchStopGuard(isMonitoringAvailable = { true }, approvalQueue = queue)
        guard.beginControl()
        try {
            val req = (queue.submit("c", "phone_click", app, "tap") as Submit.Queued).request
            assertTrue(queue.decide(req.requestId, true))
            assertEquals(ApprovalOutcome.APPROVED, queue.await(req.requestId))
            assertFalse(guard.onPendingApprovalTouchTimedOut(req.requestId))
            assertFalse(guard.isHalted())
            assertNull(guard.checkRefusal())
        } finally {
            guard.endControl()
        }
    }

    @Test
    fun pendingQueueExceptionInOnRealUserTouchHaltsFailClosed() {
        val logged = mutableListOf<String>()
        val guard = TouchStopGuard(
            isMonitoringAvailable = { true },
            onStopLogged = { logged.add(it) },
            readPendingIds = { throw IllegalStateException("queue_broken") }
        )
        guard.onRealUserTouch()
        assertTrue(guard.isHalted())
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, guard.checkRefusal())
        assertEquals(listOf(TouchStopGuard.REASON_USER_TOUCH), logged)
    }

    @Test
    fun pendingTimeoutExceptionInCancelForUserTouchHaltsFailClosed() {
        val logged = mutableListOf<String>()
        val guard = TouchStopGuard(
            isMonitoringAvailable = { true },
            onStopLogged = { logged.add(it) },
            cancelPendingForTouch = { throw IllegalStateException("cancel_broken") }
        )
        assertFalse(guard.onPendingApprovalTouchTimedOut("req-1"))
        assertTrue(guard.isHalted())
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, guard.checkRefusal())
        assertEquals(listOf(TouchStopGuard.REASON_USER_TOUCH), logged)
    }

    @Test
    fun activeControlCountReturnsToZeroAfterPolicyRefusalAndException() {
        val home = snapshot(app, uiNode(0), uiNode(1, text = "Home"), uiNode(2, text = "Go", clickable = true))
        val guard = TouchStopGuard(isMonitoringAvailable = { true })

        // 1. Policy refusal in ControlTools
        val refusedTool = ControlTools.run(
            "phone_click",
            JSONObject().put("text", "Go"),
            controlEnv(FakeDriver(home), policy = { "paused" }, touchGuard = guard)
        )
        assertTrue(refusedTool.isError)

        // 2. Exception in ControlTools
        val throwingDriver = object : ControlDriver by FakeDriver(home) {
            override fun snapshot(): ScreenSnapshot? {
                throw IllegalStateException("too_large")
            }
        }
        val crashedTool = ControlTools.run(
            "phone_click",
            JSONObject().put("text", "Go"),
            controlEnv(throwingDriver, touchGuard = guard)
        )
        assertTrue(crashedTool.isError)

        // 3. Policy refusal and exception in CommandExecutor
        val refusedCmd = CommandExecutor(
            driver = FakeDriver(home),
            policy = { "paused" },
            extraSensitive = emptyList(),
            approve = { null },
            strictness = { ApprovalStrictness.BALANCED },
            clock = { 1000L },
            touchGuard = guard
        ).run(twoStepMap(), "two_step", emptyMap())
        assertFalse(refusedCmd.ok)

        var threw = false
        try {
            CommandExecutor(
                driver = FakeDriver(home),
                policy = { throw RuntimeException("boom") },
                extraSensitive = emptyList(),
                approve = { null },
                strictness = { ApprovalStrictness.BALANCED },
                clock = { 1000L },
                touchGuard = guard
            ).run(twoStepMap(), "two_step", emptyMap())
        } catch (_: RuntimeException) {
            threw = true
        }
        assertTrue(threw)

        // If activeControlCount leaked > 0, an idle touch would halt control.
        guard.onRealUserTouch()
        assertFalse(guard.isHalted())
        assertNull(guard.checkRefusal())
    }

    @Test
    fun preferenceChangeResumesEvenWithoutOrbAndBumpsStopEpochOnPause() {
        val guard = TouchStopGuard(isMonitoringAvailable = { true })
        guard.beginControl()
        try {
            guard.onRealUserTouch()
            assertTrue(guard.isHalted())
        } finally {
            guard.endControl()
        }
        val epochAfterTouch = guard.currentStopEpoch()
        assertTrue(epochAfterTouch > 0L)

        // Simulates PhoneAccessibilityService.onPreferenceChanged when orbController == null.
        TouchStopGuard.applyPreferenceChange(Prefs.KEY_PAUSE, paused = false, controlEnabled = true, guard = guard)
        assertFalse(guard.isHalted())
        assertNull(guard.checkRefusal())

        // Pausing bumps stopEpoch even without a touch.
        TouchStopGuard.applyPreferenceChange(Prefs.KEY_PAUSE, paused = true, controlEnabled = true, guard = guard)
        val epochAfterPause = guard.currentStopEpoch()
        assertTrue(epochAfterPause > epochAfterTouch)

        // Disabling control_enabled also bumps stopEpoch, so an old epoch is rejected even after re-enabling.
        val beforeDisableEpoch = guard.currentStopEpoch()
        TouchStopGuard.applyPreferenceChange(Prefs.KEY_CONTROL_ENABLED, paused = false, controlEnabled = false, guard = guard)
        assertTrue(guard.currentStopEpoch() > beforeDisableEpoch)
        TouchStopGuard.applyPreferenceChange(Prefs.KEY_CONTROL_ENABLED, paused = false, controlEnabled = true, guard = guard)
        assertFalse(guard.isHalted())
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, guard.checkRefusal(beforeDisableEpoch))
    }

    @Test
    fun notificationReplyRespectsTouchGuardPauseAndStopEpoch() {
        val guard = TouchStopGuard(isMonitoringAvailable = { true })

        // 1. Touch during validation halts and blocks reply even if resumed before sendReply.
        var sent = false
        val afterTouchAndResume = AndroidBridgeBackend.executeNotificationReply(
            isPaused = { false },
            controlEnabled = { true },
            touchGuard = guard,
            validate = {
                guard.onRealUserTouch()
                guard.resume()
                null
            },
            sendReply = { sent = true; null }
        )
        assertTrue(afterTouchAndResume.isError)
        assertTrue(afterTouchAndResume.text.contains(TouchStopGuard.REASON_USER_TOUCH))
        assertFalse(sent)

        // 2. Pause during validation blocks reply before sendReply.
        var paused = false
        val afterPause = AndroidBridgeBackend.executeNotificationReply(
            isPaused = { paused },
            controlEnabled = { true },
            touchGuard = guard,
            validate = {
                paused = true
                null
            },
            sendReply = { sent = true; null }
        )
        assertTrue(afterPause.isError)
        assertTrue(afterPause.text.contains("paused"))
        assertFalse(sent)

        // 3. Clean path sends reply and balances activeControlCount back to 0.
        val clean = AndroidBridgeBackend.executeNotificationReply(
            isPaused = { false },
            controlEnabled = { true },
            touchGuard = guard,
            validate = { null },
            sendReply = { sent = true; null }
        )
        assertFalse(clean.isError)
        assertTrue(sent)

        guard.onRealUserTouch()
        assertFalse(guard.isHalted())
    }

    @Test
    fun inFlightCommandRefusesNextStepAfterStopAndResumeViaStopEpoch() {
        val home = snapshot(app, uiNode(0), uiNode(1, text = "Home"), uiNode(2, text = "Go", clickable = true))

        // 1. CommandExecutor: step 1 triggers pause + resume before step 2 -> step 2 must NOT run.
        val d1 = FakeDriver(home)
        val guard1 = TouchStopGuard(isMonitoringAvailable = { true })
        d1.onAction = { action ->
            if (action == "click:2") {
                guard1.onRealUserTouch()
                guard1.resume()
            }
        }
        val exec = CommandExecutor(
            driver = d1,
            policy = { null },
            extraSensitive = emptyList(),
            approve = { null },
            strictness = { ApprovalStrictness.SAFE_AUTO },
            clock = { d1.now },
            touchGuard = guard1
        )
        val cmdRes = exec.run(twoStepMap(), "two_step", emptyMap())
        assertFalse(cmdRes.ok)
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, cmdRes.status)
        assertEquals(listOf("click:2"), d1.actions)

        // 2. ControlTools: phone_wait stops and resumes mid-wait -> wait must still fail via stopEpoch.
        val d2 = FakeDriver(home)
        val guard2 = TouchStopGuard(isMonitoringAvailable = { true })
        var sleepCalls = 0
        val waitDriver = object : ControlDriver by d2 {
            override fun sleep(ms: Long) {
                sleepCalls++
                if (sleepCalls == 1) {
                    guard2.onPaused()
                    guard2.resume()
                }
            }
        }
        val waitRes = ControlTools.run("phone_wait", JSONObject().put("ms", 2000), controlEnv(waitDriver, touchGuard = guard2))
        assertTrue(waitRes.isError)
        assertTrue(waitRes.text.contains(TouchStopGuard.REASON_USER_TOUCH))
        assertEquals(1, sleepCalls)
    }

    @Test
    fun phoneWaitRechecksPolicyEverySlice() {
        val home = snapshot(app, uiNode(0), uiNode(1, text = "Home"), uiNode(2, text = "Go", clickable = true))
        val d = FakeDriver(home)
        var policyRefusal: String? = null
        var sleepCalls = 0
        val waitDriver = object : ControlDriver by d {
            override fun sleep(ms: Long) {
                sleepCalls++
                if (sleepCalls == 1) policyRefusal = "control_disabled"
            }
        }
        val env = ControlEnv(
            driver = waitDriver,
            policy = { policyRefusal },
            extraSensitive = emptyList(),
            approve = { _, _, _ -> null },
            strictness = { ApprovalStrictness.SAFE_AUTO },
            touchGuard = TouchStopGuard(isMonitoringAvailable = { true })
        )
        val res = ControlTools.run("phone_wait", JSONObject().put("ms", 2000), env)
        assertTrue(res.isError)
        val obj = JSONObject(res.text)
        assertEquals("control_disabled", obj.getString("reason"))
        assertFalse(obj.optBoolean("action_dispatched", false))
        assertEquals(1, sleepCalls)
    }

    @Test
    fun touchAfterDispatchReturnsActionDispatchedTrue() {
        val home = snapshot(app, uiNode(0), uiNode(1, text = "Home"), uiNode(2, text = "Go", clickable = true))
        val d = FakeDriver(home)
        val guard = TouchStopGuard(isMonitoringAvailable = { true })
        d.onAction = { guard.onRealUserTouch() }

        val afterRes = ControlTools.run(
            "phone_click",
            JSONObject().put("text", "Go"),
            controlEnv(d, touchGuard = guard)
        )
        assertTrue(afterRes.isError)
        val afterJson = JSONObject(afterRes.text)
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, afterJson.getString("reason"))
        assertTrue(afterJson.getBoolean("action_dispatched"))

        // Subsequent call where touch was already halted before dispatch must NOT set action_dispatched.
        val beforeRes = ControlTools.run(
            "phone_click",
            JSONObject().put("text", "Go"),
            controlEnv(d, touchGuard = guard)
        )
        assertTrue(beforeRes.isError)
        val beforeJson = JSONObject(beforeRes.text)
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, beforeJson.getString("reason"))
        assertFalse(beforeJson.optBoolean("action_dispatched", false))
    }

    @Test
    fun realTouchBetweenCommandsHaltsActiveSessionAndDisablesControl() {
        val home = snapshot(app, uiNode(0), uiNode(1, text = "Home"), uiNode(2, text = "Go", clickable = true))
        val d = FakeDriver(home)
        var sessionEnabled = true
        val logged = mutableListOf<String>()
        val guard = TouchStopGuard(
            isMonitoringAvailable = { true },
            onStopLogged = { logged.add(it) },
            isSessionActive = { sessionEnabled },
            onSessionHalted = { sessionEnabled = false }
        )

        // Touch occurs between commands when activeControlCount == 0.
        guard.onRealUserTouch()

        assertFalse(sessionEnabled)
        assertTrue(guard.isHalted())
        assertEquals(listOf(TouchStopGuard.REASON_USER_TOUCH), logged)
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, guard.checkRefusal())

        val nextCmd = ControlTools.run(
            "phone_click",
            JSONObject().put("text", "Go"),
            controlEnv(d, touchGuard = guard)
        )
        assertTrue(nextCmd.isError)
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, JSONObject(nextCmd.text).getString("reason"))
        assertTrue(d.actions.isEmpty())
    }

    @Test
    fun realTouchOutsideSessionChangesNothing() {
        var sessionEnabled = false
        var haltCalled = false
        val guard = TouchStopGuard(
            isMonitoringAvailable = { true },
            isSessionActive = { sessionEnabled },
            onSessionHalted = { haltCalled = true }
        )

        guard.onRealUserTouch()

        assertFalse(guard.isHalted())
        assertFalse(haltCalled)
        assertNull(guard.checkRefusal())
    }

    @Test
    fun lateSyntheticGestureEventIsIgnoredWhileRealTouchTriggersHalt() {
        val tracker = SyntheticTouchTracker(graceMs = 400L)
        tracker.onGestureStart(nowUptimeMs = 1000L)
        tracker.onGestureEnd(nowUptimeMs = 1120L)

        // Late deviceId == 0 event from the same dispatched gesture arrives 100ms after completion.
        assertTrue(tracker.shouldIgnoreOutsideTouch(deviceId = 0, eventTimeMs = 1010L, nowUptimeMs = 1220L))
        // A second deviceId == 0 event is NOT ignored (one synthetic touch per gesture).
        assertFalse(tracker.shouldIgnoreOutsideTouch(deviceId = 0, eventTimeMs = 1230L, nowUptimeMs = 1230L))
        // Any physical touchscreen touch (deviceId != 0) is NEVER ignored, even during active gesture.
        tracker.onGestureStart(nowUptimeMs = 2000L)
        assertFalse(tracker.shouldIgnoreOutsideTouch(deviceId = 4, eventTimeMs = 2050L, nowUptimeMs = 2050L))
    }

    @Test
    fun realTouchWithNullForegroundDuringSessionHaltsSession() {
        var sessionEnabled = true
        val fgPkg: String? = null
        val guard = TouchStopGuard(
            isMonitoringAvailable = { true },
            isSessionActive = { sessionEnabled && !ReadPolicy.isSelf(fgPkg) },
            onSessionHalted = { sessionEnabled = false }
        )

        guard.onRealUserTouch()

        assertFalse(sessionEnabled)
        assertTrue(guard.isHalted())
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, guard.checkRefusal())
    }

    @Test
    fun realTouchWithUnknownForegroundDuringSessionHaltsSession() {
        var sessionEnabled = true
        val fgPkg = "unknown"
        val guard = TouchStopGuard(
            isMonitoringAvailable = { true },
            isSessionActive = { sessionEnabled && !ReadPolicy.isSelf(fgPkg) },
            onSessionHalted = { sessionEnabled = false }
        )

        guard.onRealUserTouch()

        assertFalse(sessionEnabled)
        assertTrue(guard.isHalted())
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, guard.checkRefusal())
    }

    @Test
    fun syntheticDeviceIdMinusOneIgnoredOnceDuringGestureAndHaltsOutsideOrOnSecondEvent() {
        val tracker = SyntheticTouchTracker(graceMs = 400L)
        var sessionEnabled = true
        val guard = TouchStopGuard(
            isMonitoringAvailable = { true },
            isSessionActive = { sessionEnabled },
            onSessionHalted = { sessionEnabled = false }
        )

        // Outside any gesture, deviceId == -1 is NOT ignored and halts the session.
        assertFalse(tracker.shouldIgnoreOutsideTouch(deviceId = -1, eventTimeMs = 500L, nowUptimeMs = 500L))
        guard.onRealUserTouch()
        assertFalse(sessionEnabled)
        assertTrue(guard.isHalted())

        // Reset session for active-gesture check.
        sessionEnabled = true
        guard.resume()
        tracker.onGestureStart(nowUptimeMs = 1000L)

        // First deviceId == -1 during gesture is ignored.
        assertTrue(tracker.shouldIgnoreOutsideTouch(deviceId = -1, eventTimeMs = 1010L, nowUptimeMs = 1020L))
        assertTrue(sessionEnabled)

        // Second deviceId == -1 in the same gesture is NOT ignored and halts the session.
        assertFalse(tracker.shouldIgnoreOutsideTouch(deviceId = -1, eventTimeMs = 1030L, nowUptimeMs = 1040L))
        guard.onRealUserTouch()
        assertFalse(sessionEnabled)
        assertTrue(guard.isHalted())
    }
}
