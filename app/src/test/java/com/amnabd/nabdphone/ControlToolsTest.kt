package com.amnabd.nabdphone

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ControlToolsTest {
    private val pkg = "com.example.notes"
    private fun screen(vararg n: UiNode, rtl: Boolean = false) = snapshot(pkg, uiNode(0), *n, rtl = rtl)
    private fun run(tool: String, args: String, d: FakeDriver, env: ControlEnv = controlEnv(d)) =
        ControlTools.run(tool, JSONObject(args), env)
    private fun reason(o: ToolOutcome) = JSONObject(o.text).getString("reason")

    // ---- phone_click ----
    @Test fun clickByTextUsesTheClickableAncestor() {
        val d = FakeDriver(screen(uiNode(1, clickable = true), uiNode(2, parent = 1, text = "Save")))
        val o = run("phone_click", """{"text":"save"}""", d)
        assertFalse(o.text, o.isError)
        assertEquals(listOf("click:1"), d.actions)
    }
    @Test fun clickByNodeIdAndResourceId() {
        val n = uiNode(1, rid = "id/ok", clickable = true)
        val d = FakeDriver(screen(n))
        assertFalse(run("phone_click", """{"node_id":"${n.id}"}""", d).isError)
        assertFalse(run("phone_click", """{"resource_id":"id/ok"}""", d).isError)
        assertEquals(listOf("click:1", "click:1"), d.actions)
    }
    @Test fun ambiguousMatchIsRefused() {
        val d = FakeDriver(screen(uiNode(1, text = "OK", clickable = true), uiNode(2, text = "OK", clickable = true)))
        val o = run("phone_click", """{"text":"OK"}""", d)
        assertTrue(o.isError); assertEquals("ambiguous_match", reason(o)); assertTrue(d.actions.isEmpty())
    }
    @Test fun aStaleNodeIdIsRefused() {
        val d = FakeDriver(screen(uiNode(1, rid = "id/a", clickable = true)))
        val o = run("phone_click", """{"node_id":"1-abcdef"}""", d)
        assertEquals("stale_node", reason(o)); assertTrue(d.actions.isEmpty())
    }
    @Test fun missingElementAndBadArguments() {
        val d = FakeDriver(screen(uiNode(1, text = "A", clickable = true)))
        assertEquals("element_not_found", reason(run("phone_click", """{"text":"zzz"}""", d)))
        assertEquals("invalid_arguments", reason(run("phone_click", """{}""", d)))
        assertEquals("invalid_arguments", reason(run("phone_click", """{"text":"A","resource_id":"x"}""", d)))
        assertEquals("invalid_arguments", reason(run("phone_click", """{"text":5}""", d)))
    }
    @Test fun coordinatesNeedAMatchingLayoutDirection() {
        val ltr = FakeDriver(screen(rtl = false))
        assertEquals("layout_direction_required", reason(run("phone_click", """{"x":0.5,"y":0.5}""", ltr)))
        assertEquals("layout_direction_mismatch", reason(run("phone_click", """{"x":0.5,"y":0.5,"layout_direction":"rtl"}""", ltr)))
        assertTrue(ltr.actions.isEmpty())
        assertFalse(run("phone_click", """{"x":0.5,"y":0.25,"layout_direction":"ltr"}""", ltr).isError)
        assertEquals(listOf("clickAt:500,500"), ltr.actions)
        val rtl = FakeDriver(screen(rtl = true))
        assertEquals("layout_direction_mismatch", reason(run("phone_click", """{"x":0.5,"y":0.5,"layout_direction":"ltr"}""", rtl)))
        assertFalse(run("phone_click", """{"x":0.1,"y":0.1,"layout_direction":"rtl"}""", rtl).isError)
    }
    @Test fun coordinatesOutOfRangeAreRefused() {
        val d = FakeDriver(screen())
        assertEquals("invalid_arguments", reason(run("phone_click", """{"x":1.5,"y":0.5,"layout_direction":"ltr"}""", d)))
        assertEquals("invalid_arguments", reason(run("phone_click", """{"x":0.5,"layout_direction":"ltr"}""", d)))
    }

    // ---- phone_type ----
    @Test fun typeIntoAnEditableField() {
        val d = FakeDriver(screen(uiNode(1, rid = "id/note", editable = true)))
        val o = run("phone_type", """{"resource_id":"id/note","value":"hello"}""", d)
        assertFalse(o.isError); assertEquals(listOf("type:1:hello"), d.actions)
        assertFalse("typed text must not be echoed", o.text.contains("hello"))
    }
    @Test fun passwordAndOtpFieldsAreRefused() {
        val d = FakeDriver(screen(
            uiNode(1, rid = "id/pw", editable = true, password = true),
            uiNode(2, rid = "id/otp", editable = true, sensitive = true)
        ))
        assertEquals("password_field_refused", reason(run("phone_type", """{"resource_id":"id/pw","value":"x"}""", d)))
        assertEquals("password_field_refused", reason(run("phone_type", """{"resource_id":"id/otp","value":"1"}""", d)))
        assertTrue(d.actions.isEmpty())
    }
    @Test fun typeNeedsAnEditableTargetAndAValidValue() {
        val d = FakeDriver(screen(uiNode(1, rid = "id/b", clickable = true)))
        assertEquals("element_not_found", reason(run("phone_type", """{"resource_id":"id/b","value":"x"}""", d)))
        assertEquals("invalid_arguments", reason(run("phone_type", """{"resource_id":"id/b"}""", d)))
        assertEquals("invalid_value", reason(run("phone_type", """{"resource_id":"id/b","value":"a\u0000b"}""", d)))
        assertEquals("invalid_value", reason(run("phone_type", """{"resource_id":"id/b","value":"${"x".repeat(501)}"}""", d)))
    }

    // ---- scroll / global / wait / app / url ----
    @Test fun scrollUsesTheLargestScrollableNodeOrFallsBack() {
        val d = FakeDriver(screen(
            uiNode(1, scrollable = true, bounds = listOf(0, 0, 100, 100)),
            uiNode(2, scrollable = true, bounds = listOf(0, 0, 1000, 1500))
        ))
        assertFalse(run("phone_scroll", """{"direction":"down"}""", d).isError)
        assertEquals("scroll:2:down", d.actions.last())
        val none = FakeDriver(screen())
        run("phone_scroll", """{"direction":"UP"}""", none)
        assertEquals("scroll:null:up", none.actions.single())
        assertEquals("invalid_arguments", reason(run("phone_scroll", """{"direction":"sideways"}""", none)))
    }
    @Test fun onlyBackHomeRecentsAreAllowedAsGlobalActions() {
        val d = FakeDriver(screen())
        for (a in listOf("back", "home", "recents")) assertFalse(run("phone_global_action", """{"action":"$a"}""", d).isError)
        for (a in listOf("lock_screen", "power_dialog", "notifications", "quick_settings", "take_screenshot", "")) {
            assertEquals(a, "action_not_allowed", reason(run("phone_global_action", """{"action":"$a"}""", d)))
        }
        assertEquals(listOf("global:back", "global:home", "global:recents"), d.actions)
    }
    @Test fun waitIsBounded() {
        val d = FakeDriver(screen())
        assertFalse(run("phone_wait", """{"ms":100}""", d).isError)
        assertFalse(run("phone_wait", """{"ms":5000}""", d).isError)
        assertEquals(5100L, d.now)
        for (ms in listOf(0, 99, 5001, 600000)) assertEquals("invalid_ms", reason(run("phone_wait", """{"ms":$ms}""", d)))
        assertEquals("invalid_ms", reason(run("phone_wait", """{}""", d)))
    }
    @Test fun openAppRefusesSelfSensitiveAndInvalid() {
        val d = FakeDriver(screen())
        assertFalse(run("phone_open_app", """{"package_name":"com.example.maps"}""", d).isError)
        assertEquals("self_app", reason(run("phone_open_app", """{"package_name":"com.amnabd.nabdphone"}""", d)))
        assertEquals("sensitive_app", reason(run("phone_open_app", """{"package_name":"com.x8bit.bitwarden"}""", d)))
        assertEquals("invalid_package", reason(run("phone_open_app", """{"package_name":"x y"}""", d)))
        assertEquals(listOf("launch:com.example.maps"), d.actions)
    }
    @Test fun openUrlChecksTheUrlAndAlwaysAsksTheUser() {
        val d = FakeDriver(screen())
        val asked = mutableListOf<Triple<String, String, String>>()
        val env = controlEnv(d, approve = { t, a, s -> asked.add(Triple(t, a, s)); null })
        assertFalse(run("phone_open_url", """{"url":"https://example.com/x"}""", d, env).isError)
        assertEquals(1, asked.size)
        assertTrue(asked[0].third.contains("https://example.com/x"))
        assertEquals(listOf("url:https://example.com/x"), d.actions)
        assertEquals("local_address_not_allowed", reason(run("phone_open_url", """{"url":"https://127.0.0.1:8765/mcp"}""", d, env)))
        assertEquals("scheme_not_allowed", reason(run("phone_open_url", """{"url":"http://127.0.0.1:8765/mcp"}""", d, env)))
        assertEquals("scheme_not_allowed", reason(run("phone_open_url", """{"url":"javascript:alert(1)"}""", d, env)))
        assertEquals(1, asked.size)
    }
    @Test fun openUrlIsRefusedWhenThePersonDeniesOrDoesNotAnswer() {
        for (r in listOf("approval_denied", "approval_timeout", "approval_cancelled", "approval_flood")) {
            val d = FakeDriver(screen())
            val o = run("phone_open_url", """{"url":"https://example.com"}""", d, controlEnv(d, approve = { _, _, _ -> r }))
            assertEquals(r, reason(o)); assertTrue(d.actions.isEmpty())
        }
    }

    // ---- policy and approvals ----
    @Test fun thePolicyRunsFirstForEveryTool() {
        for (tool in ControlTools.NAMES) {
            val d = FakeDriver(screen())
            val o = ControlTools.run(tool, JSONObject("""{"url":"https://example.com","ms":100,"action":"back","package_name":"com.example.a","direction":"up","text":"a"}"""), controlEnv(d, policy = { "control_disabled" }))
            assertEquals(tool, "control_disabled", reason(o))
            assertTrue(tool, d.actions.isEmpty())
            assertEquals(0, d.snapshotCalls)
        }
    }
    @Test fun thePolicyIsCheckedAgainAfterApproval() {
        val d = FakeDriver(screen())
        var calls = 0
        val env = controlEnv(d, policy = { if (++calls >= 2) "sensitive_app" else null })
        val o = run("phone_open_url", """{"url":"https://example.com"}""", d, env)
        assertEquals("sensitive_app", reason(o)); assertTrue(d.actions.isEmpty())
    }
    @Test fun strictAsksForOrdinaryActionsAndBalancedDoesNot() {
        val d = FakeDriver(screen(uiNode(1, text = "Go", clickable = true)))
        var asked = 0
        val strict = controlEnv(d, approve = { t, a, s -> asked += 1; null }, strictness = ApprovalStrictness.STRICT)
        run("phone_click", """{"text":"Go"}""", d, strict)
        run("phone_global_action", """{"action":"back"}""", d, strict)
        assertEquals(2, asked) // STRICT asks ordinary click and global action
        asked = 0
        val off = controlEnv(d, approve = { _, _, _ -> asked++; null }, strictness = ApprovalStrictness.SAFE_AUTO)
        run("phone_click", """{"text":"Go"}""", d, off)
        run("phone_global_action", """{"action":"back"}""", d, off)
        assertEquals(0, asked)
    }
    @Test fun balancedAsksForOpenAppAndTypeButNotOrdinaryClickScrollOrWait() {
        // ControlTools reads env.driver for every tool, so each driver gets its own env; the
        // counter and strictness stay shared so the two levels see one running total.
        val go = FakeDriver(screen(uiNode(1, text = "Go", clickable = true)))
        val scroll = FakeDriver(screen(uiNode(1, scrollable = true, bounds = listOf(0, 0, 100, 100))))
        val waits = FakeDriver(screen())
        val field = FakeDriver(screen(uiNode(1, rid = "id/f", editable = true)))
        var asked = 0
        fun env(driver: FakeDriver, level: ApprovalStrictness) = controlEnv(
            driver,
            approve = { _, _, _ -> asked++; null },
            strictness = level
        )
        run("phone_open_app", """{"package_name":"com.example.a"}""", go, env(go, ApprovalStrictness.BALANCED))
        run("phone_type", """{"resource_id":"id/f","value":"x"}""", field, env(field, ApprovalStrictness.BALANCED))
        run("phone_click", """{"text":"Go"}""", go, env(go, ApprovalStrictness.BALANCED))
        run("phone_scroll", """{"direction":"down"}""", scroll, env(scroll, ApprovalStrictness.BALANCED))
        run("phone_wait", """{"ms":100}""", waits, env(waits, ApprovalStrictness.BALANCED))
        assertEquals(2, asked) // open_app + type only
        // STRICT adds the harmless tools, on their own drivers too.
        run("phone_click", """{"text":"Go"}""", go, env(go, ApprovalStrictness.STRICT))
        run("phone_scroll", """{"direction":"down"}""", scroll, env(scroll, ApprovalStrictness.STRICT))
        run("phone_wait", """{"ms":100}""", waits, env(waits, ApprovalStrictness.STRICT))
        run("phone_global_action", """{"action":"back"}""", go, env(go, ApprovalStrictness.STRICT))
        assertEquals(6, asked)
    }
    @Test fun aClickIsRefusedIfTheScreenChangedWhileWaitingForApproval() {
        val d = FakeDriver(screen(uiNode(1, rid = "id/a", clickable = true)))
        val env = controlEnv(d, approve = { _, _, _ -> d.screen = screen(uiNode(1, rid = "id/OTHER", clickable = true)); null }, strictness = ApprovalStrictness.STRICT)
        assertEquals("window_changed", reason(run("phone_click", """{"resource_id":"id/a"}""", d, env)))
        assertTrue(d.actions.isEmpty())
    }
    @Test fun noToolTakesAnAutoApproveArgument() {
        val d = FakeDriver(screen())
        var asked = 0
        val env = controlEnv(d, approve = { _, _, _ -> asked++; "approval_denied" }, strictness = ApprovalStrictness.SAFE_AUTO)
        val o = run("phone_open_url", """{"url":"https://example.com","approved":true,"auto_approve":true,"approval":"granted"}""", d, env)
        assertEquals("approval_denied", reason(o)); assertEquals(1, asked)
    }
    @Test fun anUnreadableScreenIsRefused() {
        val d = FakeDriver(null)
        assertEquals("unknown_foreground", reason(run("phone_click", """{"text":"a"}""", d)))
    }
    @Test fun resultsNeverContainTheUrlOrTypedText() {
        val d = FakeDriver(screen(uiNode(1, rid = "id/f", editable = true)))
        val o = run("phone_open_url", """{"url":"https://example.com/secret-path"}""", d)
        assertFalse(o.text.contains("secret-path")); assertFalse(o.logResult.contains("secret-path"))
    }
    @Test fun refusesSystemUiScreenForClickTypeAndScroll() {
        val sysSnap = snapshot(WindowPolicy.SYSTEM_UI_PACKAGE, uiNode(0), uiNode(1, text = "Approve", clickable = true, editable = true, scrollable = true))
        val d = FakeDriver(sysSnap)
        assertEquals("system_ui_active", reason(run("phone_click", """{"text":"Approve"}""", d)))
        assertEquals("system_ui_active", reason(run("phone_type", """{"text":"Approve","value":"x"}""", d)))
        assertEquals("system_ui_active", reason(run("phone_scroll", """{"direction":"down"}""", d)))
        assertTrue(d.actions.isEmpty())
    }
    @Test fun overlayPresentIncludesDetailInResultAndLogOnlyForOverlayRefusal() {
        val d = FakeDriver(screen())
        val overlayEnv = ControlEnv(
            driver = d,
            policy = { "overlay_present" },
            extraSensitive = emptyList(),
            approve = { _, _, _ -> null },
            strictness = { ApprovalStrictness.SAFE_AUTO },
            policyDetail = { WindowPolicy.Refusal("overlay_present", "TYPE_SYSTEM:com.example.hud") }
        )
        val o = run("phone_open_app", """{"package_name":"com.example.other"}""", d, overlayEnv)
        assertTrue(o.isError)
        val json = JSONObject(o.text)
        assertEquals("overlay_present", json.getString("reason"))
        assertEquals("TYPE_SYSTEM:com.example.hud", json.getString("detail"))
        assertEquals("refused:overlay_present(TYPE_SYSTEM:com.example.hud)", o.logResult)

        val pausedEnv = ControlEnv(
            driver = d,
            policy = { "paused" },
            extraSensitive = emptyList(),
            approve = { _, _, _ -> null },
            strictness = { ApprovalStrictness.SAFE_AUTO },
            policyDetail = { WindowPolicy.Refusal("paused") }
        )
        val p = run("phone_open_app", """{"package_name":"com.example.other"}""", d, pausedEnv)
        assertFalse(JSONObject(p.text).has("detail"))
        assertEquals("refused:paused", p.logResult)
    }

    // ---- element-risk tier ----
    @Test fun clickSendAsksEvenWhenApproveEveryIsOffAndDenialClicksNothing() {
        val d = FakeDriver(screen(uiNode(1, text = "إرسال", clickable = true)))
        var asked = 0
        val env = controlEnv(d, approve = { _, _, s -> asked++; assertTrue(s, s.contains("إرسال")); "approval_denied" })
        val o = run("phone_click", """{"text":"إرسال"}""", d, env)
        assertTrue(o.isError); assertEquals("approval_denied", reason(o))
        assertEquals(1, asked); assertTrue(d.actions.isEmpty())
    }
    @Test fun ordinaryClickDoesNotAsk() {
        val d = FakeDriver(screen(uiNode(1, text = "Save", clickable = true)))
        var asked = 0
        val env = controlEnv(d, approve = { _, _, _ -> asked++; null })
        assertFalse(run("phone_click", """{"text":"Save"}""", d, env).isError)
        assertEquals(0, asked); assertEquals(listOf("click:1"), d.actions)
    }
    @Test fun coordinateTapOnSendButtonAsks() {
        val d = FakeDriver(screen(uiNode(1, text = "Send", clickable = true, bounds = listOf(400, 900, 600, 1100))))
        var asked = 0
        val env = controlEnv(d, approve = { _, _, _ -> asked++; "approval_denied" })
        val o = run("phone_click", """{"x":0.5,"y":0.5,"layout_direction":"ltr"}""", d, env)
        assertEquals("approval_denied", reason(o)); assertEquals(1, asked); assertTrue(d.actions.isEmpty())
    }
    @Test fun coordinateTapWithNoClickableTargetAsks() {
        val d = FakeDriver(screen())
        var asked = 0
        val env = controlEnv(d, approve = { _, _, _ -> asked++; "approval_denied" })
        val o = run("phone_click", """{"x":0.5,"y":0.5,"layout_direction":"ltr"}""", d, env)
        assertEquals("approval_denied", reason(o)); assertEquals(1, asked); assertTrue(d.actions.isEmpty())
    }
    @Test fun coordinateTapOnOrdinaryButtonDoesNotAsk() {
        val d = FakeDriver(screen(uiNode(1, text = "Save", clickable = true, bounds = listOf(400, 900, 600, 1100))))
        var asked = 0
        val env = controlEnv(d, approve = { _, _, _ -> asked++; null })
        assertFalse(run("phone_click", """{"x":0.5,"y":0.5,"layout_direction":"ltr"}""", d, env).isError)
        assertEquals(0, asked); assertEquals(listOf("clickAt:500,1000"), d.actions)
    }
    @Test fun typeNewlineIntoChatFieldAsksButSearchFieldDoesNot() {
        val chat = FakeDriver(screen(uiNode(1, text = "Message", rid = "id/message_input", editable = true)))
        var asked = 0
        val chatEnv = controlEnv(chat, approve = { _, _, _ -> asked++; "approval_denied" })
        val o = run("phone_type", """{"text":"Message","value":"hello\nworld"}""", chat, chatEnv)
        assertEquals("approval_denied", reason(o)); assertEquals(1, asked); assertTrue(chat.actions.isEmpty())
        val search = FakeDriver(screen(uiNode(1, text = "Search", rid = "id/search_input", editable = true)))
        var searchAsked = 0
        val searchEnv = controlEnv(search, approve = { _, _, _ -> searchAsked++; null })
        assertFalse(run("phone_type", """{"text":"Search","value":"hello\nworld"}""", search, searchEnv).isError)
        assertEquals(0, searchAsked)
    }
    @Test fun riskChangeAfterApprovalRefusesWindowChanged() {
        val d = FakeDriver(screen(uiNode(1, rid = "id/btn", text = "Send", clickable = true)))
        val env = controlEnv(d, approve = { _, _, _ ->
            d.screen = screen(uiNode(1, rid = "id/btn", text = "Delete", clickable = true)); null
        })
        val o = run("phone_click", """{"text":"Send"}""", d, env)
        assertEquals("window_changed", reason(o)); assertTrue(d.actions.isEmpty())
    }

    // ---- stale-gesture / revision & orientation invalidation ----
    @Test fun revisionChangeBetweenDecisionAndExecutionRefusesClickTypeScrollEvenWithSameUi() {
        // Node click after approval: UI nodes look identical, only revision moved -> refused, zero actions.
        val clickDriver = FakeDriver(screen(uiNode(1, rid = "id/ok", text = "Send", clickable = true)), revision = 10L)
        val clickEnv = controlEnv(clickDriver, approve = { _, _, _ -> clickDriver.bumpRevision(); null })
        assertEquals("window_changed", reason(run("phone_click", """{"resource_id":"id/ok"}""", clickDriver, clickEnv)))
        assertTrue(clickDriver.actions.isEmpty())

        // Node click WITHOUT approval: revision moves between decision snapshot and execution snapshot.
        val noApproveClick = FakeDriver(screen(uiNode(1, rid = "id/ok", text = "Save", clickable = true)), revision = 3L)
        noApproveClick.onSnapshot = { calls -> if (calls == 2) noApproveClick.bumpRevision() }
        assertEquals("window_changed", reason(run("phone_click", """{"resource_id":"id/ok"}""", noApproveClick)))
        assertTrue(noApproveClick.actions.isEmpty())

        // Coordinate click after approval: revision moved -> refused, zero actions.
        val coordDriver = FakeDriver(screen(uiNode(1, text = "Save", clickable = true, bounds = listOf(400, 900, 600, 1100))), revision = 1L)
        val coordEnv = controlEnv(coordDriver, approve = { _, _, _ -> coordDriver.bumpRevision(); null }, strictness = ApprovalStrictness.STRICT)
        assertEquals("window_changed", reason(run("phone_click", """{"x":0.5,"y":0.5,"layout_direction":"ltr"}""", coordDriver, coordEnv)))
        assertTrue(coordDriver.actions.isEmpty())

        // Type after approval: revision moved -> refused, zero actions.
        val typeDriver = FakeDriver(screen(uiNode(1, rid = "id/msg", text = "Message", editable = true)), revision = 4L)
        val typeEnv = controlEnv(typeDriver, approve = { _, _, _ -> typeDriver.bumpRevision(); null }, strictness = ApprovalStrictness.BALANCED)
        assertEquals("window_changed", reason(run("phone_type", """{"resource_id":"id/msg","value":"hi"}""", typeDriver, typeEnv)))
        assertTrue(typeDriver.actions.isEmpty())

        // Scroll after approval (and without approval): revision moved -> refused, zero actions.
        val scrollDriver = FakeDriver(screen(uiNode(1, scrollable = true, bounds = listOf(0, 0, 1000, 1500))), revision = 7L)
        val scrollEnv = controlEnv(scrollDriver, approve = { _, _, _ -> scrollDriver.bumpRevision(); null }, strictness = ApprovalStrictness.STRICT)
        assertEquals("window_changed", reason(run("phone_scroll", """{"direction":"down"}""", scrollDriver, scrollEnv)))
        assertTrue(scrollDriver.actions.isEmpty())

        val scrollNoApprove = FakeDriver(screen(uiNode(1, scrollable = true, bounds = listOf(0, 0, 1000, 1500))), revision = 7L)
        scrollNoApprove.onSnapshot = { calls -> if (calls == 2) scrollNoApprove.bumpRevision() }
        assertEquals("window_changed", reason(run("phone_scroll", """{"direction":"down"}""", scrollNoApprove)))
        assertTrue(scrollNoApprove.actions.isEmpty())
    }

    @Test fun orientationRotationOrWindowIdChangeRefusesWithZeroActions() {
        // Orientation change on coordinate click.
        val rotCoord = FakeDriver(screen(uiNode(1, text = "Save", clickable = true, bounds = listOf(400, 900, 600, 1100))), orientation = 1, rotation = 0)
        rotCoord.onSnapshot = { calls -> if (calls == 2) { rotCoord.orientation = 2; rotCoord.rotation = 1 } }
        assertEquals("window_changed", reason(run("phone_click", """{"x":0.5,"y":0.5,"layout_direction":"ltr"}""", rotCoord)))
        assertTrue(rotCoord.actions.isEmpty())

        // 180-degree rotation (same orientation, different rotation) on node click.
        val rot180 = FakeDriver(screen(uiNode(1, rid = "id/ok", text = "Save", clickable = true)), orientation = 1, rotation = 0)
        rot180.onSnapshot = { calls -> if (calls == 2) rot180.rotation = 2 }
        assertEquals("window_changed", reason(run("phone_click", """{"resource_id":"id/ok"}""", rot180)))
        assertTrue(rot180.actions.isEmpty())

        // Window identity change on type.
        val winType = FakeDriver(screen(uiNode(1, rid = "id/note", editable = true)), windowId = 11)
        winType.onSnapshot = { calls -> if (calls == 2) winType.windowId = 12 }
        assertEquals("window_changed", reason(run("phone_type", """{"resource_id":"id/note","value":"abc"}""", winType)))
        assertTrue(winType.actions.isEmpty())

        // Orientation change on scroll.
        val rotScroll = FakeDriver(screen(uiNode(1, scrollable = true, bounds = listOf(0, 0, 1000, 1500))), orientation = 1)
        rotScroll.onSnapshot = { calls -> if (calls == 2) rotScroll.orientation = 2 }
        assertEquals("window_changed", reason(run("phone_scroll", """{"direction":"down"}""", rotScroll)))
        assertTrue(rotScroll.actions.isEmpty())
    }

    @Test fun nonNodeToolsBindToDecisionRevisionWhenSnapshotExists() {
        val urlD = FakeDriver(screen(), revision = 1L)
        val urlEnv = controlEnv(urlD, approve = { _, _, _ -> urlD.bumpRevision(); null })
        assertEquals("window_changed", reason(run("phone_open_url", """{"url":"https://example.com"}""", urlD, urlEnv)))
        assertTrue(urlD.actions.isEmpty())

        val appD = FakeDriver(screen(), revision = 1L)
        val appEnv = controlEnv(appD, approve = { _, _, _ -> appD.bumpRevision(); null }, strictness = ApprovalStrictness.BALANCED)
        assertEquals("window_changed", reason(run("phone_open_app", """{"package_name":"com.example.maps"}""", appD, appEnv)))
        assertTrue(appD.actions.isEmpty())

        val globalD = FakeDriver(screen(), revision = 1L)
        val globalEnv = controlEnv(globalD, approve = { _, _, _ -> globalD.bumpRevision(); null }, strictness = ApprovalStrictness.STRICT)
        assertEquals("window_changed", reason(run("phone_global_action", """{"action":"back"}""", globalD, globalEnv)))
        assertTrue(globalD.actions.isEmpty())

        val waitD = FakeDriver(screen(), revision = 1L)
        val waitEnv = controlEnv(waitD, approve = { _, _, _ -> waitD.bumpRevision(); null }, strictness = ApprovalStrictness.STRICT)
        assertEquals("window_changed", reason(run("phone_wait", """{"ms":200}""", waitD, waitEnv)))
        assertEquals(0L, waitD.now)
    }

    @Test fun unchangedRevisionStillActsAfterApproval() {
        val d = FakeDriver(screen(uiNode(1, rid = "id/send", text = "Send", clickable = true)), revision = 9L, windowId = 3, orientation = 1)
        var asked = 0
        val env = controlEnv(d, approve = { _, _, _ -> asked++; null })
        val o = run("phone_click", """{"resource_id":"id/send"}""", d, env)
        assertFalse(o.text, o.isError)
        assertEquals(1, asked)
        assertEquals(listOf("click:1"), d.actions)
    }

    @Test fun nonNodeActionsRequireDecisionSnapshot() {
        val d = FakeDriver(null)
        assertEquals("unknown_foreground", reason(run("phone_global_action", """{"action":"back"}""", d)))
        assertEquals("unknown_foreground", reason(run("phone_open_app", """{"package_name":"com.example.other"}""", d)))
        assertEquals("unknown_foreground", reason(run("phone_open_url", """{"url":"https://example.com"}""", d)))
        assertEquals("unknown_foreground", reason(run("phone_wait", """{"ms":200}""", d)))
        assertTrue(d.actions.isEmpty())
        assertEquals(0L, d.now)
    }
}