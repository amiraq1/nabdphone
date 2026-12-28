package com.amnabd.nabdphone

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** E1 (screenshot as MCP image content) and NP-I4 (per-tool scope check) on the pure MCP layer. */
class McpToolsTest {
    private val read = setOf(Scope.READ)

    private class Backend(var screenshot: ToolOutcome) : BridgeBackend, OAuthPort by OAuthStore() {
        val calls = mutableListOf<String>()
        val logs = mutableListOf<Triple<String, String, String>>()
        override fun checkPairingCode(code: String, clientId: String, nowMs: Long): PairingCheck = PairingCheck.Invalid
        override fun isPairingWindowOpen(nowMs: Long) = false
        override fun isPaused() = false
        override fun callTool(name: String, arguments: JSONObject?): ToolOutcome {
            calls.add(name)
            return when (name) {
                "phone_screenshot" -> screenshot
                "phone_get_tree" -> ToolOutcome(false, "{\"class\":\"View\"}", "ok")
                "phone_list_apps" -> ToolOutcome(false, "{\"apps\":[]}", "ok")
                "phone_status", "phone_list_commands", "phone_get_notifications", "phone_preview_command" -> ToolOutcome(false, "{}", "ok")
                else -> ToolOutcome(true, "{}", "invalid_tool")
            }
        }
        override fun logOperation(tool: String, clientId: String, result: String) { logs.add(Triple(tool, clientId, result)) }
    }

    private fun call(backend: Backend, tool: String, scopes: Set<String> = setOf(Scope.READ)): JSONObject {
        val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call")
            .put("params", JSONObject().put("name", tool)).toString()
        val out = McpProtocol.handleText(body, "client-1", backend, scopes)
        assertEquals(200, out.httpStatus)
        return out.json!!.getJSONObject("result")
    }

    // ---------- E1 ----------

    @Test fun successfulScreenshotIsNativeMcpImageContent() {
        val b = Backend(ToolsDispatcher.screenshotOutcome("{\"jpegBase64\":\"/9j/AAAA\"}"))
        val result = call(b, "phone_screenshot")
        assertFalse(result.getBoolean("isError"))
        val content = result.getJSONArray("content")
        assertEquals(1, content.length())
        val item = content.getJSONObject(0)
        assertEquals("image", item.getString("type"))
        assertEquals("image/jpeg", item.getString("mimeType"))
        assertEquals("/9j/AAAA", item.getString("data"))
        assertFalse(item.has("text"))
    }

    @Test fun screenshotResultHasExactlyTheDocumentedShape() {
        val result = ToolsDispatcher.mcpResult(ToolsDispatcher.screenshotOutcome("{\"jpegBase64\":\"QUJD\"}"))
        val expected = JSONObject("""{"content":[{"type":"image","data":"QUJD","mimeType":"image/jpeg"}],"isError":false}""")
        assertTrue(expected.similar(result))
    }

    @Test fun everyStructuredRefusalIsAnErrorWithoutImageData() {
        for (reason in listOf("paused", "self_app", "sensitive_app", "overlay_present", "ime_visible", "window_changed", "unknown_foreground", "capture_busy")) {
            val b = Backend(ToolsDispatcher.screenshotOutcome("{\"refused\":true,\"reason\":\"$reason\"}"))
            val result = call(b, "phone_screenshot")
            assertTrue(reason, result.getBoolean("isError"))
            val item = result.getJSONArray("content").getJSONObject(0)
            assertEquals("text", item.getString("type"))
            assertFalse(item.has("data"))
            assertFalse(item.has("mimeType"))
            val structured = JSONObject(item.getString("text"))
            assertTrue(structured.getBoolean("refused"))
            assertEquals(reason, structured.getString("reason"))
            assertEquals("refused:$reason", b.logs.last().third)
        }

        val detailed = ToolsDispatcher.screenshotOutcome("{\"refused\":true,\"reason\":\"overlay_present\",\"detail\":\"TYPE_SYSTEM:com.example.hud\"}")
        val detailResult = call(Backend(detailed), "phone_screenshot")
        assertTrue(detailResult.getBoolean("isError"))
        val detailJson = JSONObject(detailResult.getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals("overlay_present", detailJson.getString("reason"))
        assertEquals("TYPE_SYSTEM:com.example.hud", detailJson.getString("detail"))
        assertEquals("refused:overlay_present(TYPE_SYSTEM:com.example.hud)", detailed.logResult)
    }


    @Test fun captureBusyIsRetryableAndDocumentedForClients() {
        val refusal = JSONObject(ToolsDispatcher.refusalText("capture_busy"))
        assertEquals("capture_busy", refusal.getString("reason"))
        assertTrue(refusal.getBoolean("retryable"))
        val definitions = ToolsDispatcher.definitionsJson(read)
        var screenshotDescription: String? = null
        for (i in 0 until definitions.length()) {
            val definition = definitions.getJSONObject(i)
            if (definition.getString("name") == "phone_screenshot") {
                screenshotDescription = definition.getString("description")
            }
        }
        assertNotNull(screenshotDescription)
        assertTrue(screenshotDescription!!.contains("capture_busy"))
    }

    @Test fun anImageOutcomeThatIsMarkedAsAnErrorNeverCarriesImageData() {
        val result = ToolsDispatcher.mcpResult(ToolOutcome(true, "{\"refused\":true,\"reason\":\"x\"}", "refused:x", imageJpegBase64 = "SECRET"))
        assertTrue(result.getBoolean("isError"))
        assertFalse(result.toString().contains("SECRET"))
    }

    @Test fun malformedOrEmptyServiceOutputIsAFailureWithoutImage() {
        for (bad in listOf("not json", "{}", "{\"jpegBase64\":\"\"}")) {
            val o = ToolsDispatcher.screenshotOutcome(bad)
            assertTrue(bad, o.isError)
            assertNull(o.imageJpegBase64)
        }
    }

    @Test fun otherToolsStillReturnTextContent() {
        val result = call(Backend(ToolOutcome(true, "{}", "x")), "phone_get_tree")
        assertEquals("text", result.getJSONArray("content").getJSONObject(0).getString("type"))
        assertFalse(result.getBoolean("isError"))
    }

    // ---------- NP-I4 ----------

    @Test fun everyReadToolIsRefusedWithoutThePhoneReadScopeAndIsNotExecuted() {
        for (tool in ToolsDispatcher.READ_TOOLS) {
            for (scopes in listOf(emptySet(), setOf("phone:control"), setOf("openid"))) {
                val b = Backend(ToolOutcome(false, "", "ok", "AAAA"))
                val result = call(b, tool, scopes)
                assertTrue("$tool $scopes", result.getBoolean("isError"))
                assertEquals("insufficient_scope", JSONObject(result.getJSONArray("content").getJSONObject(0).getString("text")).getString("reason"))
                assertTrue("backend must not run: $tool", b.calls.isEmpty())
                assertEquals(Triple(tool, "client-1", "refused:insufficient_scope"), b.logs.single())
            }
        }
    }

    @Test fun everyReadToolRunsWhenThePhoneReadScopeIsPresent() {
        for (tool in ToolsDispatcher.READ_TOOLS) {
            val b = Backend(ToolOutcome(false, "", "ok", "AAAA"))
            val result = call(b, tool, read + "phone:control")
            assertFalse(tool, result.getBoolean("isError"))
            assertEquals(listOf(tool), b.calls)
        }
    }

    @Test fun scopeRefusalIsFailClosed() {
        assertNull(ToolsDispatcher.scopeRefusal("phone_status", listOf("phone:read")))
        assertEquals("insufficient_scope", ToolsDispatcher.scopeRefusal("phone_status", emptyList()))
        assertEquals("insufficient_scope", ToolsDispatcher.scopeRefusal("phone_get_tree", listOf("PHONE:READ")))
    }

    @Test fun unknownToolNameIsBoundedInTheErrorAndTheLog() {
        val b = Backend(ToolOutcome(true, "{}", "x"))
        val huge = "t".repeat(1_000_000)
        val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call")
            .put("params", JSONObject().put("name", huge)).toString()
        val out = McpProtocol.handleText(body, "c", b, read)
        assertTrue(out.json.toString().length < 1_000)
        assertEquals(64, b.logs.single().first.length)
    }

    @Test fun initializeReportsBuildVersionAndNoTouchStop() {
        val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize")
            .put("params", JSONObject().put("protocolVersion", "2025-06-18")).toString()
        val out = McpProtocol.handleText(body, "client-1", Backend(ToolOutcome(false, "{}", "ok")), read)
        val result = out.json!!.getJSONObject("result")
        assertEquals(BuildConfig.VERSION_NAME, result.getJSONObject("serverInfo").getString("version"))
        assertFalse(result.getString("instructions").contains("real user touch"))
    }

    @Test fun overlayRefusalTellsUserToDisableFloatingIndicator() {
        val refusal = JSONObject(ToolsDispatcher.refusalText("overlay_present"))
        assertTrue(refusal.getBoolean("retryable"))
        assertEquals("ask_user_to_disable_floating_indicator", refusal.getString("user_action"))
        assertTrue(refusal.getString("message").contains("الكرة العائمة"))
    }
}
