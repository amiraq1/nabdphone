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

    private fun launchMapFor(packageName: String): CommandMap {
        val launch = """{"id":"launch","description_ar":"افتح","type":"NAV","steps":[{"action":"launch"}]}"""
        val base = (CommandMapParser.parse(CommandMapParserTest.mapJson(ops = launch)) as ParseResult.Ok).map
        return base.copy(
            packageName = packageName,
            operations = base.operations.map { operation ->
                operation.copy(
                    steps = operation.steps.map { step ->
                        if (step.kind == StepKind.LAUNCH) step.copy(packageName = packageName) else step
                    }
                )
            }
        )
    }

    private fun runLaunch(
        packageName: String,
        allowedPackages: Set<String>?,
        oneTaskAllow: OneTaskAllowManager? = null,
        extraSensitive: List<String> = emptyList()
    ): Pair<CommandResult, FakeDriver> {
        val driver = FakeDriver(snapshot(packageName, uiNode(0), uiNode(1, text = "Home")), versionCode = 35)
        val executor = CommandExecutor(
            driver = driver,
            policy = { null },
            extraSensitive = extraSensitive,
            approve = { null },
            strictness = { ApprovalStrictness.SAFE_AUTO },
            clock = { driver.now },
            oneTaskAllow = oneTaskAllow,
            allowedPackages = allowedPackages
        )
        return executor.run(launchMapFor(packageName), "launch", emptyMap()) to driver
    }

    private class Harness(val driver: FakeDriver, val strictness: ApprovalStrictness = ApprovalStrictness.SAFE_AUTO) {
        var policyCalls = 0
        var policyAnswer: (Int) -> String? = { null }
        var approvals = mutableListOf<String>()
        var approveAnswer: String? = null
        val exec = CommandExecutor(driver, { policyCalls++; policyAnswer(policyCalls) }, emptyList(),
            { approvals.add(it); approveAnswer }, strictness = { strictness }, clock = { driver.now },
            pollIntervalMs = 100, maxTotalMs = 60_000, oneTaskAllow = null, allowedPackages = null)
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

    @Test fun actCommandsExecuteWithoutApproval() {
        val d = FakeDriver(home(uiNode(2, rid = "com.example.app:id/field", editable = true)))
        val h = Harness(d, ApprovalStrictness.SAFE_AUTO)
        val r = run(h, map(ops = actOp), "send", mapOf("body" to "hi"))
        assertTrue(r.status, r.ok)
        assertEquals(0, h.approvals.size)
        assertEquals(listOf("type:2:hi"), d.actions)
        assertFalse("params never reach the log line", r.logResult().contains("hi:") || r.logResult().contains("body"))
    }
    @Test fun safeAutoActDoesNotAskPreRun() {
        val d = FakeDriver(home(uiNode(2, rid = "com.example.app:id/field", editable = true)))
        val h = Harness(d, ApprovalStrictness.SAFE_AUTO)
        assertTrue(run(h, map(ops = actOp), "send", mapOf("body" to "hi")).ok)
        assertEquals(0, h.approvals.size)
    }

    @Test fun anActCommandExecutesEvenIfApproveWouldDeny() {
        val d = FakeDriver(home(uiNode(2, rid = "com.example.app:id/field", editable = true)))
        val h = Harness(d); h.approveAnswer = "approval_denied"
        val r = run(h, map(ops = actOp), "send", mapOf("body" to "hi"))
        assertTrue(r.status, r.ok)
        assertEquals(0, h.approvals.size)
        assertEquals(listOf("type:2:hi"), d.actions)
    }

    @Test fun navCommandsDoNotAskAtSafeAuto() {
        val d = FakeDriver(home(uiNode(2, text = "Go", clickable = true)))
        d.onAction = { d.screen = next() }
        val h = Harness(d, ApprovalStrictness.SAFE_AUTO)
        assertTrue(run(h, map(), "go_next").ok)
        assertTrue(h.approvals.isEmpty())
    }
    @Test fun balancedNavWithLaunchDoesNotAskPreRun() {
        val tapOnly = FakeDriver(home(uiNode(2, text = "Go", clickable = true)))
        tapOnly.onAction = { tapOnly.screen = next() }
        val h1 = Harness(tapOnly, ApprovalStrictness.BALANCED)
        assertTrue(run(h1, map(), "go_next").ok)
        assertTrue(h1.approvals.isEmpty())

        val launchOp = """{"id":"l","description_ar":"افتح","type":"NAV",
            "steps":[{"action":"launch"},{"action":"tap","screen":"home","element":"go","expected_screen":"next"}]}"""
        val launchD = FakeDriver(home(uiNode(2, text = "Go", clickable = true)))
        launchD.onAction = { if (it == "click:2") launchD.screen = next() }
        val h3 = Harness(launchD, ApprovalStrictness.BALANCED)
        assertTrue(run(h3, map(ops = launchOp), "l").ok)
        assertEquals(0, h3.approvals.size)
        assertEquals(listOf("launch:com.example.app", "click:2"), launchD.actions)
    }

    @Test fun launchOutsideTheAllowlistIsRefusedWithoutOneTaskAllow() {
        val pkg = "com.example.outside"
        val (result, driver) = runLaunch(pkg, allowedPackages = setOf("com.example.allowed"))
        assertEquals("app_not_allowlisted", result.status)
        assertTrue(driver.actions.isEmpty())
    }

    @Test fun ordinaryLaunchIsAllowedByTheAllowlistOrFreeControlWithoutOneTask() {
        val allowlistedPkg = "com.example.allowed"
        val (allowlistedResult, allowlistedDriver) = runLaunch(
            allowlistedPkg, allowedPackages = setOf(allowlistedPkg)
        )
        assertTrue(allowlistedResult.status, allowlistedResult.ok)
        assertEquals(listOf("launch:$allowlistedPkg"), allowlistedDriver.actions)

        val freeControlPkg = "com.example.free"
        val (freeControlResult, freeControlDriver) = runLaunch(freeControlPkg, allowedPackages = null)
        assertTrue(freeControlResult.status, freeControlResult.ok)
        assertEquals(listOf("launch:$freeControlPkg"), freeControlDriver.actions)
    }

    @Test fun sensitiveLaunchNeedsMatchingOneTaskControlEvenWhenAllowlisted() {
        val pkg = "com.example.vault"
        val (withoutGrant, noGrantDriver) = runLaunch(
            pkg, allowedPackages = setOf(pkg), extraSensitive = listOf(pkg)
        )
        assertEquals("sensitive_app", withoutGrant.status)
        assertTrue(noGrantDriver.actions.isEmpty())

        val grantForOtherApp = OneTaskAllowManager(clock = { 1_000_000L })
        assertTrue(
            grantForOtherApp.grant("com.example.other", 3, OneTaskAllowScope.READ_AND_CONTROL) is AllowGrantResult.Granted
        )
        val (blockedResult, blockedDriver) = runLaunch(
            pkg,
            allowedPackages = setOf(pkg),
            oneTaskAllow = grantForOtherApp,
            extraSensitive = listOf(pkg)
        )
        assertEquals("sensitive_app_blocked", blockedResult.status)
        assertTrue(blockedDriver.actions.isEmpty())
    }

    @Test fun oneTaskDoesNotBypassTheAllowlistForAnOrdinaryLaunch() {
        val pkg = "com.example.outside"
        val oneTask = OneTaskAllowManager(clock = { 1_000_000L })
        assertTrue(oneTask.grant(pkg, 3, OneTaskAllowScope.READ_AND_CONTROL) is AllowGrantResult.Granted)

        val (result, driver) = runLaunch(
            pkg,
            allowedPackages = setOf("com.example.allowed"),
            oneTaskAllow = oneTask
        )
        assertEquals("app_not_allowlisted", result.status)
        assertTrue(driver.actions.isEmpty())

        val sensitivePkg = "com.example.vault"
        val sensitiveAllow = OneTaskAllowManager(clock = { 1_000_000L })
        assertTrue(sensitiveAllow.grant(sensitivePkg, 3, OneTaskAllowScope.READ_AND_CONTROL) is AllowGrantResult.Granted)
        val (sensitiveResult, sensitiveDriver) = runLaunch(
            sensitivePkg,
            allowedPackages = setOf("com.example.allowed"),
            oneTaskAllow = sensitiveAllow,
            extraSensitive = listOf(sensitivePkg)
        )
        assertEquals("app_not_allowlisted", sensitiveResult.status)
        assertTrue(sensitiveDriver.actions.isEmpty())
    }

    @Test fun freeControlDoesNotAllowASensitiveLaunchWithoutOneTaskControl() {
        val pkg = "com.example.vault"
        val (withoutGrant, noGrantDriver) = runLaunch(
            pkg, allowedPackages = null, extraSensitive = listOf(pkg)
        )
        assertEquals("sensitive_app", withoutGrant.status)
        assertTrue(noGrantDriver.actions.isEmpty())

        val readOnly = OneTaskAllowManager(clock = { 1_000_000L })
        assertTrue(readOnly.grant(pkg, 3, OneTaskAllowScope.READ_ONLY) is AllowGrantResult.Granted)
        val (readOnlyResult, readOnlyDriver) = runLaunch(
            pkg, allowedPackages = null, oneTaskAllow = readOnly, extraSensitive = listOf(pkg)
        )
        assertEquals("sensitive_app_blocked", readOnlyResult.status)
        assertTrue(readOnlyDriver.actions.isEmpty())
    }

    @Test fun sensitiveLaunchWithMissingOrExpiredOneTaskGrantIsBlocked() {
        val pkg = "com.example.vault"
        val emptyManager = OneTaskAllowManager(clock = { 1_000_000L })
        val (withoutGrant, noGrantDriver) = runLaunch(
            pkg, allowedPackages = setOf(pkg), oneTaskAllow = emptyManager, extraSensitive = listOf(pkg)
        )
        assertEquals("sensitive_app_blocked", withoutGrant.status)
        assertTrue(noGrantDriver.actions.isEmpty())

        var now = 1_000_000L
        val expiredManager = OneTaskAllowManager(clock = { now })
        assertTrue(expiredManager.grant(pkg, 2, OneTaskAllowScope.READ_AND_CONTROL) is AllowGrantResult.Granted)
        now += 2 * 60_000L + 1L
        val (expired, expiredDriver) = runLaunch(
            pkg, allowedPackages = setOf(pkg), oneTaskAllow = expiredManager, extraSensitive = listOf(pkg)
        )
        assertEquals("sensitive_app_blocked", expired.status)
        assertTrue(expiredDriver.actions.isEmpty())
    }

    @Test fun oneTaskReadAndControlAllowsTheSensitiveLaunchWhenListOrFreeControlAllowsIt() {
        val pkg = "com.example.vault"
        val oneTask = OneTaskAllowManager(clock = { 1_000_000L })
        assertTrue(oneTask.grant(pkg, 3, OneTaskAllowScope.READ_AND_CONTROL) is AllowGrantResult.Granted)

        val (allowlistedResult, allowlistedDriver) = runLaunch(
            pkg, allowedPackages = setOf(pkg), oneTaskAllow = oneTask, extraSensitive = listOf(pkg)
        )
        assertTrue(allowlistedResult.status, allowlistedResult.ok)
        assertEquals(listOf("launch:$pkg"), allowlistedDriver.actions)

        val (freeControlResult, freeControlDriver) = runLaunch(
            pkg, allowedPackages = null, oneTaskAllow = oneTask, extraSensitive = listOf(pkg)
        )
        assertTrue(freeControlResult.status, freeControlResult.ok)
        assertEquals(listOf("launch:$pkg"), freeControlDriver.actions)
    }

    @Test fun extraSensitiveLaunchWithValidGrantCanContinueToClick() {
        val pkg = "com.example.user_sensitive"
        val oneTask = OneTaskAllowManager(clock = { 1_000_000L })
        assertTrue(oneTask.grant(pkg, 3, OneTaskAllowScope.READ_AND_CONTROL) is AllowGrantResult.Granted)

        val launchThenClick = """{"id":"launch_then_click","description_ar":"افتح ثم انقر","type":"NAV","steps":[{"action":"launch"},{"action":"tap","screen":"home","element":"go"}]}"""
        val mapWithClick = (CommandMapParser.parse(
            CommandMapParserTest.mapJson(ops = launchThenClick).replace("com.example.app", pkg)
        ) as ParseResult.Ok).map
        val allowedPackages = setOf(pkg, "com.example.launcher")
        val driver = FakeDriver(snapshot("com.example.launcher", uiNode(0), uiNode(1, text = "Launcher")), versionCode = 35)
        driver.onAction = { action ->
            if (action == "launch:$pkg") {
                driver.screen = snapshot(pkg, uiNode(0), uiNode(1, text = "Home"), uiNode(2, text = "Go", clickable = true))
            }
        }
        val executor = CommandExecutor(
            driver = driver,
            policy = {
                val foreground = driver.screen?.packageName
                ControlPolicy.refusal(
                    paused = false,
                    controlEnabled = true,
                    scopes = setOf(Scope.READ, Scope.CONTROL),
                    foregroundPackage = foreground,
                    extras = listOf(pkg),
                    windows = foreground?.let { listOf(WindowModel(WindowPolicy.TYPE_APPLICATION, it, true, true)) },
                    allow = oneTask,
                    allowedPackages = allowedPackages
                )
            },
            extraSensitive = listOf(pkg),
            approve = { null },
            strictness = { ApprovalStrictness.SAFE_AUTO },
            clock = { driver.now },
            oneTaskAllow = oneTask,
            allowedPackages = allowedPackages
        )

        val result = executor.run(mapWithClick, "launch_then_click", emptyMap())
        assertTrue(result.status, result.ok)
        assertEquals(listOf("launch:$pkg", "click:2"), driver.actions)
    }

    @Test fun selfAppRemainsRefusedInFreeControlAndWhenAllowlisted() {
        val oneTask = OneTaskAllowManager(clock = { 1_000_000L })
        val grant = oneTask.grant(ReadPolicy.SELF_PACKAGE, 3, OneTaskAllowScope.READ_AND_CONTROL)
        assertTrue(grant is AllowGrantResult.Refused)
        assertEquals("self_app", (grant as AllowGrantResult.Refused).reason)
        assertNull(oneTask.current())

        val (freeControlResult, freeControlDriver) = runLaunch(
            ReadPolicy.SELF_PACKAGE, allowedPackages = null, oneTaskAllow = oneTask
        )
        assertEquals("self_app", freeControlResult.status)
        assertTrue(freeControlDriver.actions.isEmpty())

        val (allowlistedResult, allowlistedDriver) = runLaunch(
            ReadPolicy.SELF_PACKAGE,
            allowedPackages = setOf(ReadPolicy.SELF_PACKAGE),
            oneTaskAllow = oneTask
        )
        assertEquals("self_app", allowlistedResult.status)
        assertTrue(allowlistedDriver.actions.isEmpty())

        assertEquals(
            "self_app",
            ControlPolicy.launchRefusal(ReadPolicy.SELF_PACKAGE, emptyList(), oneTask, allowedPackages = null)
        )
        assertEquals(
            "self_app",
            ControlPolicy.launchRefusal(
                ReadPolicy.SELF_PACKAGE,
                emptyList(),
                oneTask,
                allowedPackages = setOf(ReadPolicy.SELF_PACKAGE)
            )
        )
    }

    @Test fun strictNavDoesNotAskPreRun() {
        val d = FakeDriver(home(uiNode(2, text = "Go", clickable = true)))
        d.onAction = { d.screen = next() }
        val h = Harness(d, ApprovalStrictness.STRICT)
        assertTrue(run(h, map(), "go_next").ok)
        assertEquals(0, h.approvals.size)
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
        assertEquals("settings_home", CommandExecutor(d, { null }, emptyList(), { null }, clock = { 0L }, oneTaskAllow = null, allowedPackages = null).identify(m, settingsHome()))
        assertEquals("network_internet", CommandExecutor(d, { null }, emptyList(), { null }, clock = { 0L }, oneTaskAllow = null, allowedPackages = null).identify(m, settingsNetwork()))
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
        assertNull(CommandExecutor(d, { null }, emptyList(), { null }, clock = { 0L }, oneTaskAllow = null, allowedPackages = null).identify(m, home()))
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

    @Test fun navTapOnDeleteElementExecutesWithoutAsking() {
        val d = FakeDriver(home(uiNode(2, text = "Delete", clickable = true)))
        d.onAction = { if (it == "click:2") d.screen = next() }
        val h = Harness(d); h.approveAnswer = "approval_denied"
        val r = run(h, riskMap(tapOp(OpType.NAV)), "del")
        assertTrue(r.status, r.ok)
        assertEquals(0, h.approvals.size)
        assertEquals(listOf("click:2"), d.actions)
    }

    @Test fun actTapOnDeleteElementExecutesWithoutAsking() {
        val d = FakeDriver(home(uiNode(2, text = "Delete", clickable = true)))
        d.onAction = { if (it == "click:2") d.screen = next() }
        val h = Harness(d)
        val r = run(h, riskMap(tapOp(OpType.ACT)), "del")
        assertTrue(r.status, r.ok)
        assertEquals(0, h.approvals.size)
        assertEquals(listOf("click:2"), d.actions)
    }

    @Test fun relativeTapWithNothingUnderThePointExecutesWithoutAsking() {
        val op = Operation("go", "اذهب", OpType.NAV, false, emptyList(),
            listOf(Step(StepKind.TAP, "home", "go", null, null, null, null, null, "next", 5000)))
        val d = FakeDriver(home())
        d.onAction = { if (it.startsWith("clickAt")) d.screen = next() }
        val h = Harness(d); h.approveAnswer = "approval_timeout"
        val r = run(h, riskMap(op), "go")
        assertTrue(r.status, r.ok)
        assertEquals(0, h.approvals.size)
        assertEquals(1, d.actions.size)
    }

    @Test fun typeLiteralNewlineIntoChatAliasElementExecutesWithoutAsking() {
        val op = Operation("send", "إرسال", OpType.NAV, false, emptyList(),
            listOf(Step(StepKind.TYPE, "home", "message_field", null, null, "hi\nthere", null, null, "next", 5000)))
        val d = FakeDriver(home(uiNode(2, rid = "com.example.app:id/field", editable = true)))
        d.onAction = { if (it.startsWith("type:")) d.screen = next() }
        val h = Harness(d)
        val r = run(h, riskMap(op), "send")
        assertTrue(r.status, r.ok)
        assertEquals(0, h.approvals.size)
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
        val op = Operation("del_then_wait", "حذف", OpType.NAV, false, emptyList(),
            listOf(
                Step(StepKind.TAP, "home", "delete_btn", null, null, null, null, null, null, 5000),
                Step(StepKind.WAIT, null, null, null, null, null, null, 500, null, 5000)
            ))
        val d = FakeDriver(home(uiNode(2, text = "Delete", clickable = true)), revision = 1L)
        d.onSnapshot = { calls -> if (calls == 2) d.bumpRevision() }
        val exec = CommandExecutor(d, { null }, emptyList(), { null }, strictness = { ApprovalStrictness.SAFE_AUTO }, clock = { d.now }, oneTaskAllow = null, allowedPackages = null)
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
}
