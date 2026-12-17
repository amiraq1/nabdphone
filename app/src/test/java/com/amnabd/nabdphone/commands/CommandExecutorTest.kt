package com.amnabd.nabdphone.commands

import com.amnabd.nabdphone.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CommandExecutorTest {
    private val app = "com.example.app"

    private fun home(vararg extra: UiNode, rtl: Boolean = false) =
        snapshot(app, uiNode(0), uiNode(1, text = "Home"), *extra, rtl = rtl)
    private fun next(rtl: Boolean = false) = snapshot(app, uiNode(0), uiNode(1, rid = "com.example.app:id/next_title", text = "Next"), rtl = rtl)

    private fun map(dir: String = "ltr", ops: String = CommandMapParserTest.NAV_OP, codes: String = "[35]") =
        (CommandMapParser.parse(CommandMapParserTest.mapJson(dir = dir, ops = ops, codes = codes)) as ParseResult.Ok).map

    private class Harness(val driver: FakeDriver, val strictness: ApprovalStrictness = ApprovalStrictness.SAFE_AUTO) {
        var policyCalls = 0
        var policyAnswer: (Int) -> String? = { null }
        var approvals = mutableListOf<String>()
        var approveAnswer: String? = null
        val exec = CommandExecutor(driver, { policyCalls++; policyAnswer(policyCalls) }, emptyList(),
            { approvals.add(it); approveAnswer }, strictness = { strictness }, clock = { driver.now },
            pollIntervalMs = 100, maxTotalMs = 60_000)
    }

    private fun run(h: Harness, m: CommandMap, id: String, params: Map<String, String> = emptyMap()) = h.exec.run(m, id, params)

    @Test fun runsATapAndVerifiesTheNextScreen() {
        val d = FakeDriver(home(uiNode(2, text = "Go", clickable = true)))
        d.onAction = { if (it == "click:2") d.screen = next() }
        val r = run(Harness(d), map(), "go_next")
        assertTrue(r.status, r.ok); assertEquals("completed", r.status); assertEquals(1, r.stepsCompleted)
        assertEquals(listOf("click:2"), d.actions)
        assertEquals("cmd:go_next:NAV:steps=1/1:completed", r.logResult())
    }

    @Test fun aliasesMatchInArabicToo() {
        val d = FakeDriver(home(uiNode(2, parent = 0, desc = "اذهب", clickable = true)))
        d.onAction = { d.screen = next() }
        assertTrue(run(Harness(d), map(), "go_next").ok)
    }

    @Test fun resourceIdIsPreferredOverAliases() {
        val ops = CommandMapParserTest.NAV_OP.replace("\"go\"", "\"field\"").replace("\"expected_screen\":\"next\"", "\"expected_screen\":\"next\"")
        val d = FakeDriver(home(uiNode(2, rid = "com.example.app:id/field", clickable = true, editable = true), uiNode(3, text = "Go", clickable = true)))
        d.onAction = { d.screen = next() }
        run(Harness(d), map(ops = ops), "go_next")
        assertEquals(listOf("click:2"), d.actions)
    }

    @Test fun ambiguousMatchStopsTheRun() {
        val d = FakeDriver(home(uiNode(2, text = "Go", clickable = true), uiNode(3, text = "go", clickable = true)))
        val r = run(Harness(d), map(), "go_next")
        assertFalse(r.ok); assertEquals("ambiguous_match", r.status); assertEquals(0, r.stepsCompleted); assertEquals(0, r.stoppedAtStep)
        assertTrue(d.actions.isEmpty())
    }

    @Test fun ambiguousResourceIdStopsTheRunToo() {
        val ops = CommandMapParserTest.NAV_OP.replace("\"go\"", "\"field\"")
        val d = FakeDriver(home(uiNode(2, rid = "com.example.app:id/field", clickable = true, editable = true), uiNode(3, rid = "com.example.app:id/field", clickable = true, editable = true)))
        assertEquals("ambiguous_match", run(Harness(d), map(ops = ops), "go_next").status)
    }

    @Test fun relativeCoordinatesAreUsedOnlyWhenTheLayoutDirectionMatches() {
        // No node matches "Go": the element's relative_center is the last resort.
        val ltr = FakeDriver(home())
        ltr.onAction = { ltr.screen = next() }
        assertTrue(run(Harness(ltr), map(dir = "ltr"), "go_next").ok)
        assertEquals(listOf("clickAt:500,1000"), ltr.actions)

        val mismatch = FakeDriver(home(rtl = true))
        val r = run(Harness(mismatch), map(dir = "ltr"), "go_next")
        assertEquals("layout_direction_mismatch", r.status)
        assertTrue(mismatch.actions.isEmpty())

        val mismatch2 = FakeDriver(home(rtl = false))
        assertEquals("layout_direction_mismatch", run(Harness(mismatch2), map(dir = "rtl"), "go_next").status)
        assertTrue(mismatch2.actions.isEmpty())
    }

    @Test fun noRelativeCenterMeansElementNotFound() {
        val ops = CommandMapParserTest.NAV_OP.replace("\"go\"", "\"field\"")
        val d = FakeDriver(home())
        assertEquals("element_not_found", run(Harness(d), map(ops = ops), "go_next").status)
    }

    @Test fun theRunStopsWhenTheExpectedScreenIsNotReached() {
        val d = FakeDriver(home(uiNode(2, text = "Go", clickable = true)))
        // The tap "works" but the screen never changes.
        val ops = """{"id":"two","description_ar":"x","type":"NAV","steps":[
            {"action":"tap","screen":"home","element":"go","expected_screen":"next","timeout_ms":500},
            {"action":"tap","screen":"home","element":"go"}]}"""
        val r = run(Harness(d), map(ops = ops), "two")
        assertFalse(r.ok); assertEquals("expected_screen_not_reached", r.status)
        assertEquals(0, r.stepsCompleted); assertEquals(0, r.stoppedAtStep)
        assertEquals("only the first step ran", listOf("click:2"), d.actions)
        assertTrue("it polled and waited before giving up", d.now >= 500)
    }

    @Test fun aWrongScreenAfterAStepAlsoStops() {
        val d = FakeDriver(home(uiNode(2, text = "Go", clickable = true)))
        d.onAction = { d.screen = snapshot(app, uiNode(0), uiNode(1, text = "Something else")) }
        assertEquals("expected_screen_not_reached", run(Harness(d), map(), "go_next").status)
    }

    @Test fun theStepMustStartOnItsDeclaredScreen() {
        val d = FakeDriver(next())
        assertEquals("unexpected_screen", run(Harness(d), map(), "go_next").status)
        val unknown = FakeDriver(snapshot(app, uiNode(0), uiNode(1, text = "???")))
        assertEquals("unknown_screen", run(Harness(unknown), map(), "go_next").status)
        val other = FakeDriver(snapshot("com.other", uiNode(0), uiNode(1, text = "Home")))
        assertEquals("unexpected_app", run(Harness(other), map(), "go_next").status)
    }

    @Test fun theMapVersionIsCheckedAgainstTheInstalledApp() {
        val d = FakeDriver(home(uiNode(2, text = "Go", clickable = true)), versionCode = 99)
        val r = run(Harness(d), map(), "go_next")
        assertEquals("map_version_mismatch", r.status); assertTrue(d.actions.isEmpty())
        assertEquals("map_version_mismatch", run(Harness(FakeDriver(home(), versionCode = null)), map(), "go_next").status)
    }

    @Test fun thePolicyRunsBeforeEveryStep() {
        val ops = """{"id":"three","description_ar":"x","type":"NAV","steps":[
            {"action":"wait","ms":100},{"action":"wait","ms":100},{"action":"wait","ms":100}]}"""
        val d = FakeDriver(home())
        val h = Harness(d)
        assertTrue(run(h, map(ops = ops), "three").ok)
        assertEquals("one check before the run plus one per step", 4, h.policyCalls)

        val d2 = FakeDriver(home())
        val h2 = Harness(d2)
        h2.policyAnswer = { n -> if (n == 3) "sensitive_app" else null } // the policy flips before step 2
        val r = run(h2, map(ops = ops), "three")
        assertEquals("sensitive_app", r.status); assertEquals(1, r.stepsCompleted); assertEquals(1, r.stoppedAtStep)
        assertEquals(100L, d2.now)
    }

    @Test fun aPausedPolicyRefusesBeforeAnyAction() {
        val d = FakeDriver(home(uiNode(2, text = "Go", clickable = true)))
        val h = Harness(d); h.policyAnswer = { "paused" }
        val r = run(h, map(), "go_next")
        assertEquals("paused", r.status); assertTrue(d.actions.isEmpty())
    }

    private val actOp = """{"id":"send","description_ar":"إرسال رسالة","type":"ACT","params":["body"],
        "steps":[{"action":"type","screen":"home","element":"field","param":"body"}]}"""

    @Test fun actCommandsAlwaysAskForApproval() {
        val d = FakeDriver(home(uiNode(2, rid = "com.example.app:id/field", editable = true)))
        val h = Harness(d, ApprovalStrictness.SAFE_AUTO)
        val r = run(h, map(ops = actOp), "send", mapOf("body" to "hi"))
        assertTrue(r.status, r.ok)
        assertEquals(1, h.approvals.size)
        assertTrue(h.approvals[0].contains("send"))
        assertEquals(listOf("type:2:hi"), d.actions)
        assertFalse("params never reach the log line", r.logResult().contains("hi:") || r.logResult().contains("body"))
    }
    @Test fun safeAutoActAsksPreRun() {
        // ACT asks at every level, including SAFE_AUTO (the floor).
        val d = FakeDriver(home(uiNode(2, rid = "com.example.app:id/field", editable = true)))
        val h = Harness(d, ApprovalStrictness.SAFE_AUTO)
        assertTrue(run(h, map(ops = actOp), "send", mapOf("body" to "hi")).ok)
        assertEquals(1, h.approvals.size)
    }

    @Test fun anActCommandIsRefusedWhenNotApproved() {
        for (answer in listOf("approval_denied", "approval_timeout", "approval_cancelled", "approval_flood")) {
            val d = FakeDriver(home(uiNode(2, rid = "com.example.app:id/field", editable = true)))
            val h = Harness(d); h.approveAnswer = answer
            val r = run(h, map(ops = actOp), "send", mapOf("body" to "hi"))
            assertEquals(answer, r.status); assertTrue(d.actions.isEmpty()); assertEquals(0, r.stepsCompleted)
        }
    }

    @Test fun navCommandsDoNotAskAtSafeAuto() {
        val d = FakeDriver(home(uiNode(2, text = "Go", clickable = true)))
        d.onAction = { d.screen = next() }
        val h = Harness(d, ApprovalStrictness.SAFE_AUTO)
        assertTrue(run(h, map(), "go_next").ok)
        assertTrue(h.approvals.isEmpty())
    }
    @Test fun balancedNavWithLaunchAsksPreRunButPlainTapDoesNot() {
        // NAV with a TAP only: no pre-run ask at BALANCED.
        val tapOnly = FakeDriver(home(uiNode(2, text = "Go", clickable = true)))
        tapOnly.onAction = { tapOnly.screen = next() }
        val h1 = Harness(tapOnly, ApprovalStrictness.BALANCED)
        assertTrue(run(h1, map(), "go_next").ok)
        assertTrue(h1.approvals.isEmpty())

        // NAV containing a LAUNCH step: one pre-run ask at BALANCED.
        // A LAUNCH step starts the app's home screen; the tap is what moves to next.
        val launchOp = """{"id":"l","description_ar":"افتح","type":"NAV",
            "steps":[{"action":"launch"},{"action":"tap","screen":"home","element":"go","expected_screen":"next"}]}"""
        val launchD = FakeDriver(home(uiNode(2, text = "Go", clickable = true)))
        launchD.onAction = { if (it == "click:2") launchD.screen = next() }
        val h3 = Harness(launchD, ApprovalStrictness.BALANCED)
        assertTrue(run(h3, map(ops = launchOp), "l").ok)
        assertEquals(1, h3.approvals.size)
        assertEquals(listOf("launch:com.example.app", "click:2"), launchD.actions)
    }
    @Test fun strictNavAsksPreRunEvenTapOnly() {
        val d = FakeDriver(home(uiNode(2, text = "Go", clickable = true)))
        d.onAction = { d.screen = next() }
        val h = Harness(d, ApprovalStrictness.STRICT)
        assertTrue(run(h, map(), "go_next").ok)
        assertEquals(1, h.approvals.size)
    }
    @Test fun balancedNavScrollOnlyDoesNotAskPreRun() {
        val ops = """{"id":"s","description_ar":"انزل","type":"NAV",
            "steps":[{"action":"wait","ms":100},{"action":"scroll","screen":"home","direction":"down"}]}"""
        val d = FakeDriver(home(uiNode(2, scrollable = true, bounds = listOf(0, 0, 1000, 1800))))
        val h = Harness(d, ApprovalStrictness.BALANCED)
        assertTrue(run(h, map(ops = ops), "s").ok)
        assertTrue(h.approvals.isEmpty())
        // No element named: the executor scrolls the largest scrollable node, so the step never needs "list".
        assertEquals("scroll:2:down", d.actions.last())
    }

    @Test fun typingIntoASensitiveFieldIsRefused() {
        val d = FakeDriver(home(uiNode(2, rid = "com.example.app:id/field", editable = true, sensitive = true)))
        val r = run(Harness(d), map(ops = actOp), "send", mapOf("body" to "123456"))
        assertEquals("password_field_refused", r.status); assertTrue(d.actions.isEmpty())
    }

    @Test fun parametersMustMatchTheDeclaration() {
        val d = FakeDriver(home(uiNode(2, rid = "com.example.app:id/field", editable = true)))
        assertEquals("invalid_params", run(Harness(d), map(ops = actOp), "send", emptyMap()).status)
        assertEquals("invalid_params", run(Harness(d), map(ops = actOp), "send", mapOf("body" to "a", "extra" to "b")).status)
        assertEquals("invalid_params", run(Harness(d), map(ops = actOp), "send", mapOf("body" to "a\u0000b")).status)
        assertEquals("unknown_command", run(Harness(d), map(), "nope").status)
    }

    @Test fun aRunLongerThanTheBudgetStops() {
        val steps = (1..20).joinToString(",") { """{"action":"wait","ms":5000}""" }
        val ops = """{"id":"long","description_ar":"x","type":"NAV","steps":[$steps]}"""
        val d = FakeDriver(home())
        val r = run(Harness(d), map(ops = ops), "long")
        assertEquals("command_timeout", r.status)
        assertTrue(r.stepsCompleted in 10..13)
    }

    // ---- the bundled Android Settings map on a fake screen tree ----
    private fun settingsMap() =
        (CommandMapParser.parse(File("src/main/assets/maps/android_settings.json").readText()) as ParseResult.Ok).map
    private val pkg = "com.android.settings"
    private fun settingsHome() = snapshot(
        pkg, uiNode(0), uiNode(1, text = "Search settings"),
        uiNode(2, clickable = true), uiNode(3, parent = 2, text = "Network & internet"),
        uiNode(4, scrollable = true, bounds = listOf(0, 0, 1000, 1800))
    )
    private fun settingsNetwork() = snapshot(pkg, uiNode(0), uiNode(1, text = "Network & internet"), uiNode(2, text = "Internet"))

    @Test fun runsTheBundledSettingsMapOnAFakeScreen() {
        val d = FakeDriver(snapshot("com.android.launcher", uiNode(0)), versionCode = 35)
        d.onAction = { a ->
            if (a.startsWith("launch:")) d.screen = settingsHome()
            if (a == "click:2") d.screen = settingsNetwork()
        }
        val m = settingsMap()
        val r = run(Harness(d), m, "open_network_settings")
        assertTrue(r.status, r.ok)
        assertEquals(2, r.stepsCompleted)
        assertEquals(listOf("launch:com.android.settings", "click:2"), d.actions)
        assertEquals("settings_home", CommandExecutor(d, { null }, emptyList(), { null }, clock = { 0L }).identify(m, settingsHome()))
        assertEquals("network_internet", CommandExecutor(d, { null }, emptyList(), { null }, clock = { 0L }).identify(m, settingsNetwork()))
    }

    @Test fun theBundledMapScrollsAndRefusesAnUnsupportedVersion() {
        val d = FakeDriver(snapshot("x.y", uiNode(0)), versionCode = 35)
        d.onAction = { if (it.startsWith("launch:")) d.screen = settingsHome() }
        assertTrue(run(Harness(d), settingsMap(), "scroll_settings_down").ok)
        assertEquals("scroll:4:down", d.actions.last())
        val old = FakeDriver(settingsHome(), versionCode = 21)
        assertEquals("map_version_mismatch", run(Harness(old), settingsMap(), "open_settings").status)
    }

    @Test fun anAmbiguousScreenIdentityIsNotGuessed() {
        val twin = """{"id":"twin","anchors":[{"texts":["Home"]}],"elements":[]}"""
        val m = (CommandMapParser.parse(CommandMapParserTest.mapJson(extraScreens = ",$twin")) as ParseResult.Ok).map
        val d = FakeDriver(home())
        assertNull(CommandExecutor(d, { null }, emptyList(), { null }, clock = { 0L }).identify(m, home()))
        assertEquals("unknown_screen", run(Harness(d), m, "go_next").status)
    }

    private fun riskMap(op: Operation): CommandMap {
        val homeScreen = MapScreen("home", listOf(Anchor(null, listOf("Home"))), mapOf(
            "delete_btn" to MapElement("delete_btn", null, "button", listOf("Delete", "حذف"), 0.5 to 0.5),
            "go" to MapElement("go", null, "button", listOf("Go"), 0.5 to 0.5),
            "message_field" to MapElement("message_field", "com.example.app:id/field", "text_field", listOf("رسالة"), null)
        ))
        val nextScreen = MapScreen("next", listOf(Anchor("com.example.app:id/next_title", emptyList())), emptyMap())
        return CommandMap(1, "1.0", app, listOf(35), false, mapOf("home" to homeScreen, "next" to nextScreen), listOf(op))
    }

    private fun tapOp(type: OpType) = Operation("del", "حذف", type, type == OpType.ACT, emptyList(),
        listOf(Step(StepKind.TAP, "home", "delete_btn", null, null, null, null, null, "next", 5000)))

    @Test fun navTapOnDeleteElementAsksAndDenialStopsBeforeClick() {
        val d = FakeDriver(home(uiNode(2, text = "Delete", clickable = true)))
        val h = Harness(d); h.approveAnswer = "approval_denied"
        val r = run(h, riskMap(tapOp(OpType.NAV)), "del")
        assertEquals("approval_denied", r.status)
        assertEquals(1, h.approvals.size)
        assertTrue(h.approvals[0].contains("حذف"))
        assertTrue(d.actions.isEmpty())
    }

    @Test fun actTapOnDeleteElementAsksPreRunAndAgainForTheRiskStep() {
        val d = FakeDriver(home(uiNode(2, text = "Delete", clickable = true)))
        d.onAction = { if (it == "click:2") d.screen = next() }
        val h = Harness(d)
        val r = run(h, riskMap(tapOp(OpType.ACT)), "del")
        assertTrue(r.status, r.ok)
        assertEquals(2, h.approvals.size)
        assertEquals(listOf("click:2"), d.actions)
    }

    @Test fun relativeTapWithNothingUnderThePointAsks() {
        val op = Operation("go", "اذهب", OpType.NAV, false, emptyList(),
            listOf(Step(StepKind.TAP, "home", "go", null, null, null, null, null, "next", 5000)))
        val d = FakeDriver(home())
        d.onAction = { if (it.startsWith("clickAt")) d.screen = next() }
        val h = Harness(d); h.approveAnswer = "approval_timeout"
        val r = run(h, riskMap(op), "go")
        assertEquals("approval_timeout", r.status)
        assertEquals(1, h.approvals.size)
        assertTrue(d.actions.isEmpty())
    }

    @Test fun typeLiteralNewlineIntoChatAliasElementAsks() {
        val op = Operation("send", "إرسال", OpType.NAV, false, emptyList(),
            listOf(Step(StepKind.TYPE, "home", "message_field", null, null, "hi\nthere", null, null, "next", 5000)))
        val d = FakeDriver(home(uiNode(2, rid = "com.example.app:id/field", editable = true)))
        d.onAction = { if (it.startsWith("type:")) d.screen = next() }
        val h = Harness(d)
        val r = run(h, riskMap(op), "send")
        assertTrue(r.status, r.ok)
        assertEquals(1, h.approvals.size)
        assertEquals(1, d.actions.size)
    }

    @Test fun typeSingleLineIntoChatAliasElementDoesNotAsk() {
        val op = Operation("send", "إرسال", OpType.NAV, false, emptyList(),
            listOf(Step(StepKind.TYPE, "home", "message_field", null, null, "hi", null, null, "next", 5000)))
        val d = FakeDriver(home(uiNode(2, rid = "com.example.app:id/field", editable = true)))
        d.onAction = { if (it.startsWith("type:")) d.screen = next() }
        val h = Harness(d)
        val r = run(h, riskMap(op), "send")
        assertTrue(r.status, r.ok)
        assertTrue(h.approvals.isEmpty())
    }

    @Test fun stepRevisionChangeStopsFailClosedAndRunsNoLaterSteps() {
        // High-risk tap step followed by a wait step: revision changes during step approval -> stops at step 0.
        val op = Operation("del_then_wait", "حذف", OpType.NAV, false, emptyList(),
            listOf(
                Step(StepKind.TAP, "home", "delete_btn", null, null, null, null, null, null, 5000),
                Step(StepKind.WAIT, null, null, null, null, null, null, 500, null, 5000)
            ))
        val d = FakeDriver(home(uiNode(2, text = "Delete", clickable = true)), revision = 1L)
        val exec = CommandExecutor(d, { null }, emptyList(), { d.bumpRevision(); null }, strictness = { ApprovalStrictness.SAFE_AUTO }, clock = { d.now })
        val r = exec.run(riskMap(op), "del_then_wait", emptyMap())
        assertFalse(r.ok)
        assertEquals("window_changed", r.status)
        assertEquals(0, r.stepsCompleted)
        assertEquals(0, r.stoppedAtStep)
        assertTrue(d.actions.isEmpty())
        assertEquals(0L, d.now)
    }

    @Test fun relativeTapRevisionChangeStopsFailClosed() {
        val op = Operation("go", "اذهب", OpType.NAV, false, emptyList(),
            listOf(Step(StepKind.TAP, "home", "go", null, null, null, null, null, "next", 5000)))
        val d = FakeDriver(home(uiNode(2, text = "Other", clickable = true, bounds = listOf(0, 0, 1000, 2000))), revision = 3L)
        d.onSnapshot = { calls -> if (calls == 2) d.bumpRevision() }
        val r = run(Harness(d), riskMap(op), "go")
        assertFalse(r.ok)
        assertEquals("window_changed", r.status)
        assertTrue(d.actions.isEmpty())
    }

    @Test fun stepRevisionOrRotationChangeWithoutApprovalStopsBeforeActing() {
        // Ordinary TAP: revision bumps between step decision snapshot and pre-action check.
        val tapD = FakeDriver(home(uiNode(2, text = "Go", clickable = true)), revision = 2L)
        tapD.onSnapshot = { calls -> if (calls == 2) tapD.bumpRevision() }
        val tapRes = run(Harness(tapD), map(), "go_next")
        assertFalse(tapRes.ok)
        assertEquals("window_changed", tapRes.status)
        assertEquals(0, tapRes.stoppedAtStep)
        assertTrue(tapD.actions.isEmpty())

        // SCROLL step: orientation changes before scroll executes.
        val scrollOp = """{"id":"s","description_ar":"انزل","type":"NAV",
            "steps":[{"action":"scroll","screen":"home","direction":"down"},{"action":"wait","ms":200}]}"""
        val scrollD = FakeDriver(home(uiNode(2, scrollable = true, bounds = listOf(0, 0, 1000, 1800))), orientation = 1)
        scrollD.onSnapshot = { calls -> if (calls == 2) scrollD.orientation = 2 }
        val scrollRes = run(Harness(scrollD), map(ops = scrollOp), "s")
        assertFalse(scrollRes.ok)
        assertEquals("window_changed", scrollRes.status)
        assertEquals(0, scrollRes.stoppedAtStep)
        assertTrue(scrollD.actions.isEmpty())
        assertEquals(0L, scrollD.now)

        // TYPE step: revision changes before typing.
        val typeOp = """{"id":"t","description_ar":"اكتب","type":"ACT","params":["body"],
            "steps":[{"action":"type","screen":"home","element":"field","param":"body"}]}"""
        val typeD = FakeDriver(home(uiNode(2, rid = "com.example.app:id/field", editable = true)), revision = 5L)
        typeD.onSnapshot = { calls -> if (calls == 2) typeD.bumpRevision() }
        val typeRes = run(Harness(typeD), map(ops = typeOp), "t", mapOf("body" to "hello"))
        assertFalse(typeRes.ok)
        assertEquals("window_changed", typeRes.status)
        assertTrue(typeD.actions.isEmpty())
    }

    @Test fun preRunApprovalWindowOrRevisionChangeStopsFailClosed() {
        // Same-app window change (revision bump) during pre-run approval -> stops before step 0.
        val d = FakeDriver(home(uiNode(2, text = "Go", clickable = true)), revision = 1L)
        val exec = CommandExecutor(
            d, { null }, emptyList(),
            approve = { d.bumpRevision(); null },
            strictness = { ApprovalStrictness.STRICT },
            clock = { d.now }
        )
        val r = exec.run(map(), "go_next", emptyMap())
        assertFalse(r.ok)
        assertEquals("window_changed", r.status)
        assertEquals(0, r.stepsCompleted)
        assertEquals(0, r.stoppedAtStep)
        assertTrue(d.actions.isEmpty())

        // Missing snapshot before pre-run approval -> refuses unknown_foreground.
        val nullD = FakeDriver(null)
        val nullExec = CommandExecutor(nullD, { null }, emptyList(), { null }, strictness = { ApprovalStrictness.STRICT }, clock = { nullD.now })
        val nullRes = nullExec.run(map(), "go_next", emptyMap())
        assertFalse(nullRes.ok)
        assertEquals("unknown_foreground", nullRes.status)
        assertTrue(nullD.actions.isEmpty())
    }
}
