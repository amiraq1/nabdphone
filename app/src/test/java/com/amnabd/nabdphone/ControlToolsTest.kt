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
    @Test fun openUrlChecksTheUrlWithoutAskingUser() {
        val d = FakeDriver(screen())
        val asked = mutableListOf<Triple<String, String, String>>()
        val env = controlEnv(d, approve = { t, a, s -> asked.add(Triple(t, a, s)); null })
        assertFalse(run("phone_open_url", """{"url":"https://example.com/x"}""", d, env).isError)
        assertEquals(0, asked.size)
        assertEquals(listOf("url:https://example.com/x"), d.actions)
        assertEquals("local_address_not_allowed", reason(run("phone_open_url", """{"url":"https://127.0.0.1:8765/mcp"}""", d, env)))
        assertEquals("scheme_not_allowed", reason(run("phone_open_url", """{"url":"http://127.0.0.1:8765/mcp"}""", d, env)))
        assertEquals("scheme_not_allowed", reason(run("phone_open_url", """{"url":"javascript:alert(1)"}""", d, env)))
        assertEquals(0, asked.size)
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
    @Test fun strictAndBalancedDoNotAskForApproval() {
        val d = FakeDriver(screen(uiNode(1, text = "Go", clickable = true)))
        var asked = 0
        val strict = controlEnv(d, approve = { _, _, _ -> asked += 1; null }, strictness = ApprovalStrictness.STRICT)
        assertFalse(run("phone_click", """{"text":"Go"}""", d, strict).isError)
        assertFalse(run("phone_global_action", """{"action":"back"}""", d, strict).isError)
        assertEquals(0, asked)
        val off = controlEnv(d, approve = { _, _, _ -> asked++; null }, strictness = ApprovalStrictness.SAFE_AUTO)
        assertFalse(run("phone_click", """{"text":"Go"}""", d, off).isError)
        assertFalse(run("phone_global_action", """{"action":"back"}""", d, off).isError)
        assertEquals(0, asked)
    }
    @Test fun allToolsExecuteWithoutHumanApproval() {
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
        assertFalse(run("phone_open_app", """{"package_name":"com.example.a"}""", go, env(go, ApprovalStrictness.BALANCED)).isError)
        assertFalse(run("phone_type", """{"resource_id":"id/f","value":"x"}""", field, env(field, ApprovalStrictness.BALANCED)).isError)
        assertFalse(run("phone_click", """{"text":"Go"}""", go, env(go, ApprovalStrictness.STRICT)).isError)
        assertFalse(run("phone_scroll", """{"direction":"down"}""", scroll, env(scroll, ApprovalStrictness.STRICT)).isError)
        assertFalse(run("phone_wait", """{"ms":100}""", waits, env(waits, ApprovalStrictness.STRICT)).isError)
        assertFalse(run("phone_global_action", """{"action":"back"}""", go, env(go, ApprovalStrictness.STRICT)).isError)
        assertEquals(0, asked)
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

    // ---- element-risk tier (no human approval requested) ----
    @Test fun clickSendExecutesWithoutHumanApproval() {
        val d = FakeDriver(screen(uiNode(1, text = "إرسال", clickable = true)))
        var asked = 0
        val env = controlEnv(d, approve = { _, _, _ -> asked++; "approval_denied" })
        val o = run("phone_click", """{"text":"إرسال"}""", d, env)
        assertFalse(o.text, o.isError)
        assertEquals(0, asked); assertEquals(listOf("click:1"), d.actions)
    }
    @Test fun ordinaryClickDoesNotAsk() {
        val d = FakeDriver(screen(uiNode(1, text = "Save", clickable = true)))
        var asked = 0
        val env = controlEnv(d, approve = { _, _, _ -> asked++; null })
        assertFalse(run("phone_click", """{"text":"Save"}""", d, env).isError)
        assertEquals(0, asked); assertEquals(listOf("click:1"), d.actions)
    }
    @Test fun coordinateTapOnSendButtonExecutesWithoutAsking() {
        val d = FakeDriver(screen(uiNode(1, text = "Send", clickable = true, bounds = listOf(400, 900, 600, 1100))))
        var asked = 0
        val env = controlEnv(d, approve = { _, _, _ -> asked++; "approval_denied" })
        val o = run("phone_click", """{"x":0.5,"y":0.5,"layout_direction":"ltr"}""", d, env)
        assertFalse(o.text, o.isError); assertEquals(0, asked); assertEquals(listOf("clickAt:500,1000"), d.actions)
    }
    @Test fun coordinateTapWithNoClickableTargetExecutesWithoutAsking() {
        val d = FakeDriver(screen())
        var asked = 0
        val env = controlEnv(d, approve = { _, _, _ -> asked++; "approval_denied" })
        val o = run("phone_click", """{"x":0.5,"y":0.5,"layout_direction":"ltr"}""", d, env)
        assertFalse(o.text, o.isError); assertEquals(0, asked); assertEquals(listOf("clickAt:500,1000"), d.actions)
    }
    @Test fun coordinateTapOnOrdinaryButtonDoesNotAsk() {
        val d = FakeDriver(screen(uiNode(1, text = "Save", clickable = true, bounds = listOf(400, 900, 600, 1100))))
        var asked = 0
        val env = controlEnv(d, approve = { _, _, _ -> asked++; null })
        assertFalse(run("phone_click", """{"x":0.5,"y":0.5,"layout_direction":"ltr"}""", d, env).isError)
        assertEquals(0, asked); assertEquals(listOf("clickAt:500,1000"), d.actions)
    }
    @Test fun typeNewlineIntoChatAndSearchFieldsExecutesWithoutAsking() {
        val chat = FakeDriver(screen(uiNode(1, text = "Message", rid = "id/message_input", editable = true)))
        var asked = 0
        val chatEnv = controlEnv(chat, approve = { _, _, _ -> asked++; "approval_denied" })
        val o = run("phone_type", """{"text":"Message","value":"hello\nworld"}""", chat, chatEnv)
        assertFalse(o.text, o.isError); assertEquals(0, asked); assertEquals(listOf("type:1:hello\nworld"), chat.actions)
        val search = FakeDriver(screen(uiNode(1, text = "Search", rid = "id/search_input", editable = true)))
        var searchAsked = 0
        val searchEnv = controlEnv(search, approve = { _, _, _ -> searchAsked++; null })
        assertFalse(run("phone_type", """{"text":"Search","value":"hello\nworld"}""", search, searchEnv).isError)
        assertEquals(0, searchAsked)
    }

    // ---- stale-gesture / revision & orientation invalidation ----
    @Test fun revisionChangeBetweenDecisionAndExecutionRefusesClickTypeScrollEvenWithSameUi() {
        // Node click: revision moves between decision snapshot and execution snapshot -> refused, zero actions.
        val noApproveClick = FakeDriver(screen(uiNode(1, rid = "id/ok", text = "Save", clickable = true)), revision = 3L)
        noApproveClick.onSnapshot = { calls -> if (calls == 2) noApproveClick.bumpRevision() }
        assertEquals("window_changed", reason(run("phone_click", """{"resource_id":"id/ok"}""", noApproveClick)))
        assertTrue(noApproveClick.actions.isEmpty())

        // Coordinate click: revision moved between decision and execution -> refused, zero actions.
        val coordDriver = FakeDriver(screen(uiNode(1, text = "Save", clickable = true, bounds = listOf(400, 900, 600, 1100))), revision = 1L)
        coordDriver.onSnapshot = { calls -> if (calls == 2) coordDriver.bumpRevision() }
        assertEquals("window_changed", reason(run("phone_click", """{"x":0.5,"y":0.5,"layout_direction":"ltr"}""", coordDriver)))
        assertTrue(coordDriver.actions.isEmpty())

        // Type: revision moved between decision and execution -> refused, zero actions.
        val typeDriver = FakeDriver(screen(uiNode(1, rid = "id/msg", text = "Message", editable = true)), revision = 4L)
        typeDriver.onSnapshot = { calls -> if (calls == 2) typeDriver.bumpRevision() }
        assertEquals("window_changed", reason(run("phone_type", """{"resource_id":"id/msg","value":"hi"}""", typeDriver)))
        assertTrue(typeDriver.actions.isEmpty())

        // Scroll: revision moved between decision and execution -> refused, zero actions.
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

    @Test fun unchangedRevisionStillActsWithoutApproval() {
        val d = FakeDriver(screen(uiNode(1, rid = "id/send", text = "Send", clickable = true)), revision = 9L, windowId = 3, orientation = 1)
        var asked = 0
        val env = controlEnv(d, approve = { _, _, _ -> asked++; null })
        val o = run("phone_click", """{"resource_id":"id/send"}""", d, env)
        assertFalse(o.text, o.isError)
        assertEquals(0, asked)
        assertEquals(listOf("click:1"), d.actions)
    }

    // ---- include_post_state (PR-1: none | summary) ----
    @Test fun postStateNoneKeepsTodaysResponseExactly() {
        val d = FakeDriver(screen(uiNode(1, text = "Save", clickable = true)))
        val plain = run("phone_click", """{"text":"Save"}""", d)
        val none = run("phone_click", """{"text":"Save","include_post_state":"none"}""", d)
        assertFalse(plain.isError); assertFalse(none.isError)
        assertEquals(plain.text, none.text)
        assertFalse(JSONObject(none.text).has("post_state"))
        assertFalse(JSONObject(none.text).has("post_state_error"))
    }

    @Test fun postStateSummaryAfterSuccessfulClick() {
        val d = FakeDriver(screen(uiNode(1, text = "Save", clickable = true)))
        d.onAction = { d.screen = snapshot("com.example.other", uiNode(0), uiNode(1, text = "Done"), rtl = true, w = 1220, h = 2712) }
        val o = run("phone_click", """{"text":"Save","include_post_state":"summary"}""", d)
        assertFalse(o.text, o.isError)
        val post = JSONObject(o.text).getJSONObject("post_state")
        assertEquals("summary", post.getString("mode"))
        assertEquals("com.example.other", post.getString("package"))
        assertTrue(post.getBoolean("rtl"))
        assertEquals(1220, post.getInt("width_px"))
        assertEquals(2712, post.getInt("height_px"))
        assertEquals(2, post.getInt("element_count"))
        assertTrue(post.getBoolean("window_changed"))
        assertEquals(listOf("click:1"), d.actions)
    }

    @Test fun postStateSummarySameWindowReportsNoChange() {
        val d = FakeDriver(screen(uiNode(1, text = "Toggle", clickable = true)))
        val o = run("phone_click", """{"text":"Toggle","include_post_state":"summary"}""", d)
        assertFalse(o.text, o.isError)
        val post = JSONObject(o.text).getJSONObject("post_state")
        assertEquals(pkg, post.getString("package"))
        assertFalse(post.getBoolean("window_changed"))
    }

    @Test fun postStateReadRefusalKeepsActionSuccess() {
        // The click opens a sensitive app: success stays success, summary is refused, action ran once.
        val d = FakeDriver(screen(uiNode(1, text = "Open", clickable = true)))
        d.onAction = { d.screen = snapshot("com.x8bit.bitwarden", uiNode(0)) }
        val o = run("phone_click", """{"text":"Open","include_post_state":"summary"}""", d)
        assertFalse(o.text, o.isError)
        assertTrue(JSONObject(o.text).getBoolean("ok"))
        assertEquals("sensitive_app", JSONObject(o.text).getString("post_state_error"))
        assertFalse(JSONObject(o.text).has("post_state"))
        assertEquals(listOf("click:1"), d.actions)
    }

    @Test fun postStateUnknownForegroundKeepsActionSuccess() {
        val d = FakeDriver(screen(uiNode(1, text = "Open", clickable = true)))
        d.onAction = { d.screen = null }
        val o = run("phone_click", """{"text":"Open","include_post_state":"summary"}""", d)
        assertFalse(o.text, o.isError)
        assertEquals("unknown_foreground", JSONObject(o.text).getString("post_state_error"))
        assertEquals(listOf("click:1"), d.actions)
    }

    @Test fun postStateInvalidValueRefusedBeforeActing() {
        val d = FakeDriver(screen(uiNode(1, text = "Save", clickable = true)))
        assertEquals("invalid_arguments", reason(run("phone_click", """{"text":"Save","include_post_state":"interactive"}""", d)))
        assertEquals("invalid_arguments", reason(run("phone_click", """{"text":"Save","include_post_state":5}""", d)))
        assertTrue(d.actions.isEmpty())
    }

    @Test fun postStateRefusalBeforeDispatchHasNoPostState() {
        val d = FakeDriver(screen(uiNode(1, text = "Save", clickable = true)))
        val o = run("phone_click", """{"text":"missing","include_post_state":"summary"}""", d)
        assertTrue(o.isError)
        assertEquals("element_not_found", reason(o))
        assertFalse(JSONObject(o.text).has("post_state"))
        assertFalse(JSONObject(o.text).has("post_state_error"))
        assertTrue(d.actions.isEmpty())
    }

    @Test fun postStateSummaryOnWaitAndGlobalAction() {
        val d = FakeDriver(screen(uiNode(1, text = "Home", clickable = true)))
        val wait = run("phone_wait", """{"ms":100,"include_post_state":"summary"}""", d)
        assertFalse(wait.text, wait.isError)
        assertEquals(pkg, JSONObject(wait.text).getJSONObject("post_state").getString("package"))
        val home = run("phone_global_action", """{"action":"home","include_post_state":"summary"}""", d)
        assertFalse(home.text, home.isError)
        assertEquals("summary", JSONObject(home.text).getJSONObject("post_state").getString("mode"))
    }
}
