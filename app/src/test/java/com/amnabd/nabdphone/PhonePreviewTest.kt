package com.amnabd.nabdphone

import com.amnabd.nabdphone.commands.CommandExecutor
import com.amnabd.nabdphone.commands.CommandMapParser
import com.amnabd.nabdphone.commands.CommandPreview
import com.amnabd.nabdphone.commands.ParseResult
import com.amnabd.nabdphone.commands.PreviewDriver
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PhonePreviewTest {
    private val pkg = "com.example.notes"
    private val mapText = """
        {
          "schema_version": 1,
          "map_version": "1",
          "package": "$pkg",
          "target_version_codes": [7],
          "layout_direction": "ltr",
          "screens": [
            {
              "id": "main",
              "anchors": [{"texts": ["Notes"]}],
              "elements": [
                {"id": "save", "resource_id": "save", "semantic_type": "button", "aliases": ["Save"], "relative_center": [0.5, 0.9]},
                {"id": "body", "resource_id": "body", "semantic_type": "text_field", "aliases": ["Message"]},
                {"id": "ghost", "semantic_type": "button", "aliases": ["Ghost"]}
              ]
            }
          ],
          "operations": [
            {"id": "save_note", "description_ar": "احفظ الملاحظة", "type": "ACT", "steps": [
              {"action": "wait", "ms": 100},
              {"action": "tap", "screen": "main", "element": "save"}
            ]},
            {"id": "send_note", "description_ar": "أرسل الملاحظة", "type": "ACT", "requires_approval": true, "params": ["text"], "steps": [
              {"action": "wait", "ms": 100},
              {"action": "type", "screen": "main", "element": "body", "param": "text"},
              {"action": "tap", "screen": "main", "element": "save"}
            ]},
            {"id": "send_literal", "description_ar": "اكتب نص حرفي", "type": "ACT", "steps": [
              {"action": "type", "screen": "main", "element": "body", "text": "a\nb"}
            ]}
          ]
        }
    """.trimIndent()
    private fun map(): com.amnabd.nabdphone.commands.CommandMap =
        (CommandMapParser.parse(mapText) as ParseResult.Ok).map

    private fun mapWithLaunch(): com.amnabd.nabdphone.commands.CommandMap {
        val launch = "\"id\":\"launch_notes\",\"description_ar\":\"افتح الملاحظات\",\"type\":\"NAV\",\"steps\":[{\"action\":\"launch\"}]"
        val json = mapText.replace("\"operations\": [", "\"operations\": [{$launch},")
        return (CommandMapParser.parse(json) as ParseResult.Ok).map
    }

    private val driver = object : PreviewDriver {
        val actions = mutableListOf<String>()
        override fun snapshot() = snapshot(
            pkg,
            uiNode(0),
            uiNode(1, rid = "save", text = "Save", clickable = true),
            uiNode(2, rid = "body", text = "", editable = true, cls = "android.widget.EditText"),
            uiNode(3, text = "Notes")
        )
        override fun installedVersionCode(packageName: String) = 7L
    }

    private fun driverWith(snap: ScreenSnapshot): PreviewDriver = object : PreviewDriver {
        override fun snapshot() = snap
        override fun installedVersionCode(packageName: String) = 7L
    }

    private fun preview(map: com.amnabd.nabdphone.commands.CommandMap, id: String, params: Map<String, String>, paused: Boolean = false, guardOn: Boolean = true) =
        CommandPreview(driver, emptyList(), guardOn, paused, oneTaskAllow = null, allowedPackages = null).preview(map, id, params)

    // ---- pure preview behaviour ----

    @Test fun okPreviewReportsDryRunAndDoesNotExecute() {
        val r = preview(map(), "save_note", emptyMap())
        assertTrue(r.ok)
        assertEquals("preview", r.status)
        val o = r.toJson()
        assertTrue(o.getBoolean("dry_run"))
        assertFalse(o.getBoolean("executed"))
        assertTrue(driver.actions.isEmpty())
        assertEquals("preview:cmd:save_note:steps=2:preview", r.logResult())
    }

    @Test fun launchPreviewUsesTheRuntimeAllowlistAndFreeControlMode() {
        val launchMap = mapWithLaunch()
        val blocked = CommandPreview(driver, emptyList(), true, false, oneTaskAllow = null, allowedPackages = emptySet())
            .preview(launchMap, "launch_notes", emptyMap())
        assertTrue(blocked.ok)
        assertEquals("blocked_guard", blocked.steps.single().state)

        val freeControl = CommandPreview(driver, emptyList(), true, false, oneTaskAllow = null, allowedPackages = null)
            .preview(launchMap, "launch_notes", emptyMap())
        assertTrue(freeControl.ok)
        assertEquals("ready", freeControl.steps.single().state)
        assertTrue(driver.actions.isEmpty())
    }


    @Test fun sensitiveLaunchPreviewMatchesExecutorWithAndWithoutOneTaskControl() {
        val launchMap = mapWithLaunch()
        val sensitivePkg = launchMap.packageName
        val allowed = setOf(sensitivePkg)
        val noGrant = OneTaskAllowManager(clock = { 1_000_000L })
        val blockedPreview = CommandPreview(
            driver, listOf(sensitivePkg), true, false, oneTaskAllow = noGrant, allowedPackages = allowed
        ).preview(launchMap, "launch_notes", emptyMap())
        val blockedDriver = FakeDriver(snapshot(sensitivePkg, uiNode(0), uiNode(1, text = "Notes")), versionCode = 7)
        val blockedExecution = CommandExecutor(
            driver = blockedDriver,
            policy = { null },
            extraSensitive = listOf(sensitivePkg),
            approve = { null },
            strictness = { ApprovalStrictness.SAFE_AUTO },
            clock = { blockedDriver.now },
            oneTaskAllow = noGrant,
            allowedPackages = allowed
        ).run(launchMap, "launch_notes", emptyMap())
        assertEquals("sensitive_app_blocked", blockedPreview.status)
        assertEquals(blockedExecution.status, blockedPreview.status)
        assertFalse(blockedExecution.ok)
        assertTrue(blockedPreview.steps.all { it.state == "blocked_guard" })

        val validGrant = OneTaskAllowManager(clock = { 1_000_000L })
        assertTrue(validGrant.grant(sensitivePkg, 3, OneTaskAllowScope.READ_AND_CONTROL) is AllowGrantResult.Granted)
        val readyPreview = CommandPreview(
            driver, listOf(sensitivePkg), true, false, oneTaskAllow = validGrant, allowedPackages = allowed
        ).preview(launchMap, "launch_notes", emptyMap())
        val readyDriver = FakeDriver(snapshot(sensitivePkg, uiNode(0), uiNode(1, text = "Notes")), versionCode = 7)
        val readyExecution = CommandExecutor(
            driver = readyDriver,
            policy = { null },
            extraSensitive = listOf(sensitivePkg),
            approve = { null },
            strictness = { ApprovalStrictness.SAFE_AUTO },
            clock = { readyDriver.now },
            oneTaskAllow = validGrant,
            allowedPackages = allowed
        ).run(launchMap, "launch_notes", emptyMap())
        assertTrue(readyPreview.ok)
        assertTrue(readyExecution.ok)
        assertEquals("ready", readyPreview.steps.single().state)
    }

    @Test fun typeWithMultilineValueNeedsApprovalAndNeverRuns() {
        // The executor rejects ISO controls (newline included) in params, and the preview mirrors it.
        // The multiline value must come from a parameter, not a literal, to hit that path.
        val r = preview(map(), "send_note", mapOf("text" to "a\nb"))
        assertFalse(r.ok)
        assertEquals("invalid_params", r.status)
        assertTrue(driver.actions.isEmpty())
    }

    @Test fun sendLiteralMultilineNeedsApprovalAndNeverRuns() {
        // The value is passed in "text", so the multiline string is still not a param and is
        // not rejected up front; the map must require approval before the step can run, and a dry
        // run never executes it.
        val r = preview(map(), "send_literal", emptyMap())
        assertTrue(r.ok)
        val typeStep = r.steps.first { it.index == 0 }
        assertEquals("TYPE", typeStep.kind)
        assertEquals("needs_risk_approval", typeStep.state)
        assertEquals("SEND", typeStep.riskCategory)
        assertTrue(r.requiresApproval)
        assertTrue(driver.actions.isEmpty())
    }

        @Test fun badParamsAreRejected() {
        val r = preview(map(), "send_note", mapOf("nope" to "x"))
        assertEquals("invalid_params", r.status)
        assertFalse(r.ok)
    }

    @Test fun pausedPreviewIsBlocked() {
        val r = preview(map(), "save_note", emptyMap(), paused = true)
        assertFalse(r.ok)
        assertEquals("paused", r.status)
        assertTrue(driver.actions.isEmpty())
    }

    @Test fun unknownCommandIsReported() {
        val r = preview(map(), "nope", emptyMap())
        assertFalse(r.ok)
        assertEquals("unknown_command", r.status)
    }

    // ---- wiring: scope / pause / control switch / orb / log ----

    @Test fun previewNeedsReadScopeButNotControl() {
        assertEquals(Scope.READ, ToolsDispatcher.requiredScope("phone_preview_command"))
        assertNull(ToolsDispatcher.scopeRefusal("phone_preview_command", listOf(Scope.READ)))
        assertEquals("insufficient_scope", ToolsDispatcher.scopeRefusal("phone_preview_command", emptyList()))
        assertEquals("insufficient_scope", ToolsDispatcher.scopeRefusal("phone_preview_command", listOf(Scope.CONTROL)))
        assertTrue("phone_preview_command" in ToolsDispatcher.READ_TOOLS)
        assertFalse("phone_preview_command" in ToolsDispatcher.CONTROL_TOOLS)
    }

    @Test fun previewIsReadInTheLogAndOrb() {
        assertEquals(LogPresenter.Tool.PREVIEW_COMMAND, LogPresenter.toolOf("phone_preview_command"))
        assertEquals(LogPresenter.Category.READ, LogPresenter.categoryOf("phone_preview_command", "preview:cmd:save_note:steps=2:preview"))
        assertEquals(LogPresenter.Category.ERROR, LogPresenter.categoryOf("phone_preview_command", "preview:cmd:save_note:steps=2:sensitive_app"))
        assertTrue("phone_preview_command" in ORB_READING_TOOLS)
        assertEquals(
            OrbVisualState.READING,
            deriveOrbVisualState(
                OrbVisualInputs(
                    activeToolName = "phone_preview_command",
                    orbEnabled = true,
                    bridgeRunning = true
                )
            )
        )
        // A refusal is still an error entry: it is not a control category and, per the log rules, not a read.
        assertEquals(LogPresenter.Category.ERROR, LogPresenter.categoryOf("phone_preview_command", "refused:paused"))
        assertNotEquals(LogPresenter.Category.READ, LogPresenter.categoryOf("phone_preview_command", "refused:paused"))
        assertFalse("phone_preview_command" in ToolsDispatcher.CONTROL_TOOLS)
    }

    @Test fun definitionExposesOnlyTheReadToken() {
        val names = ToolsDispatcher.definitionsJson(setOf(Scope.READ)).let { a ->
            (0 until a.length()).map { a.getJSONObject(it).getString("name") }
        }
        assertTrue("phone_preview_command" in names)
        // Without phone:control, no control tool is advertised.
        val controlNames = ToolsDispatcher.definitionsJson(setOf(Scope.READ)).let { a ->
            (0 until a.length()).map { a.getJSONObject(it).getString("name") }.filter { it in ToolsDispatcher.CONTROL_TOOLS }
        }
        assertTrue(controlNames.isEmpty())

        val def = ToolsDispatcher.definitionsJson(setOf(Scope.READ)).let { a ->
            (0 until a.length()).map { a.getJSONObject(it) }.first { it.getString("name") == "phone_preview_command" }
        }
        val schema = def.getJSONObject("inputSchema")
        val req = schema.getJSONArray("required")
        assertEquals(listOf("package_name", "id"), (0 until req.length()).map { req.getString(it) })
        val params = schema.getJSONObject("properties").getJSONObject("params")
        assertEquals("object", params.getString("type"))
        val v = params.getJSONObject("additionalProperties")
        assertEquals("string", v.getString("type"))
        assertEquals(200, v.getInt("maxLength"))
    }

    // ---- relative taps and dry-run safety states ----

    @Test fun relativeTapClassifiesTheNodeUnderThePointNotJustTheLabel() {
        // The map label is ordinary, but the actual node under the tap point is a send button.
        val screen = snapshot(
            pkg,
            uiNode(0),
            uiNode(1, rid = "body", text = "", editable = true, cls = "android.widget.EditText"),
            uiNode(2, rid = "save", text = "Send", clickable = true, bounds = listOf(0, 1800, 1000, 2000)),
            uiNode(3, text = "Notes")
        )
        val withRelative = object : PreviewDriver {
            override fun snapshot() = screen
            override fun installedVersionCode(packageName: String) = 7L
        }
        val r = CommandPreview(withRelative, emptyList(), true, false, null, null)
            .preview(mapWithRelativeSave(), "save_note", emptyMap())
        val tap = r.steps.first { it.index == 0 }
        assertEquals("needs_risk_approval", tap.state)
        assertEquals("SEND", tap.riskCategory)
    }

    @Test fun relativeTapWithOrdinaryNodeIsReady() {
        // Both the map label and the actual node are ordinary: the coordinate fallback is ready.
        val screen = snapshot(
            pkg,
            uiNode(0),
            uiNode(1, rid = "body", text = "", editable = true, cls = "android.widget.EditText"),
            uiNode(2, rid = "ok", text = "OK", clickable = true, bounds = listOf(0, 1800, 1000, 2000)),
            uiNode(3, text = "Notes")
        )
        val withRelative = object : PreviewDriver {
            override fun snapshot() = screen
            override fun installedVersionCode(packageName: String) = 7L
        }
        val r = CommandPreview(withRelative, emptyList(), true, false, null, null)
            .preview(mapWithRelativeSave(), "save_note", emptyMap())
        val tap = r.steps.first { it.index == 0 }
        assertEquals("ready", tap.state)
        assertEquals("relative_coordinates", tap.fallback)
        assertNull(tap.bounds)
    }

    @Test fun relativeTapWithNoClickableUnderThePointNeedsApproval() {
        // No clickable node under the point and an ordinary map label: still cannot tap there blindly.
        val screen = snapshot(
            pkg,
            uiNode(0),
            uiNode(1, rid = "body", text = "", editable = true, cls = "android.widget.EditText"),
            uiNode(2, rid = "save", text = "Save", clickable = false, bounds = listOf(0, 1800, 1000, 2000)),
            uiNode(3, text = "Notes")
        )
        val withRelative = object : PreviewDriver {
            override fun snapshot() = screen
            override fun installedVersionCode(packageName: String) = 7L
        }
        val r = CommandPreview(withRelative, emptyList(), true, false, null, null)
            .preview(mapWithRelativeSave(), "save_note", emptyMap())
        val tap = r.steps.first { it.index == 0 }
        assertEquals("needs_risk_approval", tap.state)
        assertNull(tap.riskCategory)
    }

    private fun mapWithRelativeSave(): com.amnabd.nabdphone.commands.CommandMap {
        val json = """
            {
              "schema_version": 1,
              "map_version": "1",
              "package": "$pkg",
              "target_version_codes": [7],
              "layout_direction": "ltr",
              "screens": [
                {
                  "id": "main",
                  "anchors": [{"texts": ["Notes"]}],
                  "elements": [
                    {"id": "save", "semantic_type": "button", "aliases": ["Save"], "relative_center": [0.5, 0.9]}
                  ]
                }
              ],
              "operations": [
                {"id": "save_note", "description_ar": "احفظ الملاحظة", "type": "NAV", "steps": [
                  {"action": "tap", "screen": "main", "element": "save"}
                ]}
              ]
            }
        """.trimIndent()
        return (CommandMapParser.parse(json) as ParseResult.Ok).map
    }

    @Test fun sensitiveForegroundPreviewBlocksEveryStep() {
        // The current app is sensitive (and a Send node is on screen): a dry run must not even read it.
        val sensitive = snapshot(
            "org.fedorahosted.freeotp",
            uiNode(0),
            uiNode(1, rid = "send", text = "Send", clickable = true, bounds = listOf(0, 1900, 1000, 2000))
        )
        val guarded = object : PreviewDriver {
            override fun snapshot() = sensitive
            override fun installedVersionCode(packageName: String) = 7L
        }
        val r = CommandPreview(guarded, emptyList(), true, false, null, null)
            .preview(map(), "save_note", emptyMap())
        assertFalse(r.ok)
        assertEquals("sensitive_app", r.status)
        assertTrue(r.steps.all { it.state == "blocked_guard" })
        assertTrue(r.steps.all { it.bounds == null && it.nodeId == null })
        assertNull(r.currentPackage)
        val text = r.toJson().toString()
        assertFalse(text.contains("freeotp"))
        assertFalse(text.contains("Send"))
    }

    @Test fun missingTargetIsReportedNotFallenBackToCoordinates() {
        // "ghost" is defined but has no relative_center and is not on screen: the preview must say so.
        val json = """
            {
              "schema_version": 1,
              "map_version": "1",
              "package": "$pkg",
              "target_version_codes": [7],
              "layout_direction": "ltr",
              "screens": [
                {
                  "id": "main",
                  "anchors": [{"texts": ["Notes"]}],
                  "elements": [
                    {"id": "save", "resource_id": "save", "semantic_type": "button", "aliases": ["Save"], "relative_center": [0.5, 0.9]},
                    {"id": "body", "resource_id": "body", "semantic_type": "text_field", "aliases": ["Message"]},
                    {"id": "ghost", "semantic_type": "button", "aliases": ["Ghost"]}
                  ]
                }
              ],
              "operations": [
                {"id": "ghost_tap", "description_ar": "اضغط عنصر غير موجود", "type": "NAV", "steps": [
                  {"action": "wait", "ms": 100},
                  {"action": "tap", "screen": "main", "element": "ghost"}
                ]}
              ]
            }
        """.trimIndent()
        val ghostMap = (CommandMapParser.parse(json) as ParseResult.Ok).map
        val r = preview(ghostMap, "ghost_tap", emptyMap())
        assertTrue(r.ok)
        assertEquals("preview", r.status)
        val tap = r.steps.first { it.index == 1 }
        assertEquals("target_missing", tap.state)
        assertEquals("ghost", tap.element)
        // The default driver's screen has a Notes anchor but no Ghost, so the screen is identified
        // and only the missing target is reported; an unidentified screen would say pending_screen.
        assertEquals("main", r.currentScreen)
    }

    @Test fun otherForegroundWaitIsReadyTapIsPendingScreen() {
        // A foreground app that is not the map's: the wait is still ready, the tap cannot be
        // evaluated against a screen that does not exist yet.
        val other = driverWith(snapshot("com.other.app", uiNode(0)))
        val r = CommandPreview(other, emptyList(), true, false, null, null)
            .preview(map(), "save_note", emptyMap())
        assertTrue(r.ok)
        assertEquals("preview", r.status)
        val wait = r.steps.first { it.index == 0 }
        assertEquals("WAIT", wait.kind)
        assertEquals("ready", wait.state)
        val tap = r.steps.first { it.index == 1 }
        assertEquals("TAP", tap.kind)
        assertEquals("pending_screen", tap.state)
        assertNull(tap.bounds)
        assertNull(tap.nodeId)
    }
}
