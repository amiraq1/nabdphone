package com.amnabd.nabdphone

import org.json.JSONArray
import org.json.JSONObject

/** Dispatches read tools. Tree/screenshot MUST go through ReadPolicy; fail closed. */
object ToolsDispatcher {
    val READ_TOOLS = listOf(
        "phone_status", "phone_get_tree", "phone_screenshot", "phone_list_apps",
        "phone_list_commands", "phone_get_notifications", "phone_preview_command"
    )

    /** Tools that act on the phone. They need phone:control, the in-app control switch, and pass ControlPolicy. */
    val CONTROL_TOOLS = ControlTools.NAMES + listOf("phone_run_command", "phone_reply_notification")

    val ALL_TOOLS = READ_TOOLS + CONTROL_TOOLS

    /** Returns refusal reason or null if allowed. Mirrors ReadPolicy semantics. */
    fun checkAllowed(tool: String, paused: Boolean, guardOn: Boolean, pkg: String?, extras: List<String>): String? {
        if (tool == "phone_get_tree" || tool == "phone_screenshot") {
            return ReadPolicy.refusal(paused, guardOn, pkg, extras)
        }
        if (paused && tool != "phone_status") return "paused"
        return null
    }

    /** phone:read for read tools, phone:control for everything that acts on the phone. */
    fun requiredScope(tool: String): String = if (tool in CONTROL_TOOLS) Scope.CONTROL else Scope.READ

    /** Returns "insufficient_scope" when the token does not grant what [tool] needs, else null. Fail closed. */
    fun scopeRefusal(tool: String, grantedScopes: Collection<String>): String? =
        if (requiredScope(tool) in grantedScopes) null else "insufficient_scope"

    private data class ErrorMeta(val retryable: Boolean, val userAction: String)

    private fun errorMeta(reason: String): ErrorMeta = when (reason) {
        "window_changed", "stale_ref", "capture_timeout", "capture_failed", "capture_busy", "read_failed",
        "expected_screen_not_reached", "command_timeout" -> ErrorMeta(true, "none")
        "app_not_allowlisted", "reply_not_allowlisted" -> ErrorMeta(false, "ask_user_to_allowlist_app")
        "sensitive_app_blocked" -> ErrorMeta(false, "ask_user_to_enable_one_task_allow")
        "paused" -> ErrorMeta(false, "ask_user_to_resume_bridge")
        "control_disabled" -> ErrorMeta(false, "ask_user_to_enable_control")
        "screen_locked" -> ErrorMeta(false, "ask_user_to_unlock_screen")
        "funnel_control_disabled" -> ErrorMeta(false, "ask_user_to_switch_from_funnel_or_allow")
        "self_app" -> ErrorMeta(false, "ask_user_to_leave_nabdphone")
        "control_stopped" -> ErrorMeta(false, "ask_user_to_enable_control")
        "accessibility_unavailable" -> ErrorMeta(false, "ask_user_to_enable_accessibility")
        "notification_access_disabled" -> ErrorMeta(false, "ask_user_to_enable_notification_access")
        "overlay_present" -> ErrorMeta(true, "ask_user_to_disable_floating_indicator")
        "system_ui_active", "ime_visible", "multi_window" -> ErrorMeta(true, "ask_user_to_clear_foreground_overlay")
        else -> ErrorMeta(false, "none")
    }

    /** Structured refusal text, the same shape the Android backend produces. */
    fun refusalText(reason: String, detail: String? = null, actionDispatched: Boolean = false): String {
        val meta = errorMeta(reason)
        val obj = JSONObject()
            .put("refused", true)
            .put("code", reason)
            .put("reason", reason)
            .put("retryable", meta.retryable)
            .put("user_action", meta.userAction)
        if (!detail.isNullOrBlank()) obj.put("detail", detail)
        if (actionDispatched) obj.put("action_dispatched", true)
        if (reason == "overlay_present") {
            obj.put("user_action_required", true)
                .put(
                    "message",
                    "توجد نافذة عائمة فوق الشاشة تمنع اللقطة. اطلب من المستخدم تعطيل المؤشر/الكرة العائمة " +
                        "من إعدادات NabdPhone (وإغلاق أي نافذة عائمة أخرى) ثم إعادة المحاولة."
                )
        }
        if (reason == "sensitive_app_blocked") {
            obj.put("app_protected", true)
                .put("user_action_required", true)
                .put(
                    "message",
                    "هذا التطبيق محمي. المستخدم وحده يستطيع فتح تطبيق نبض فون وتفعيل «السماح المؤقت لمهمة واحدة» لهذا التطبيق. " +
                        "لا تطلب من المستخدم أي طريقة أخرى ولا تحاول الالتفاف على الحماية."
                )
        }
        return obj.toString()
    }

    /**
     * Turns the screenshot JSON produced by the accessibility service into a tool outcome.
     * Success becomes image content; anything else (a refusal, malformed output, a missing image) is an error with no image data.
     */
    fun screenshotOutcome(serviceJson: String): ToolOutcome {
        val obj = try { JSONObject(serviceJson) } catch (e: Exception) { return ToolOutcome(true, refusalText("read_failed"), "refused:read_failed") }
        if (obj.optBoolean("refused", false)) {
            val reason = obj.optString("reason", "refused").ifBlank { "refused" }
            val detail = obj.optString("detail", "").ifBlank { null }
            val log = if (detail != null) "refused:$reason($detail)" else "refused:$reason"
            return ToolOutcome(true, refusalText(reason, detail), log)
        }
        val jpeg = obj.optString("jpegBase64", "")
        if (jpeg.isEmpty()) return ToolOutcome(true, refusalText("capture_failed"), "refused:capture_failed")
        return ToolOutcome(false, "", "ok", imageJpegBase64 = jpeg)
    }

    /** MCP tools/call result for [outcome]: image content for a successful screenshot, text otherwise. */
    fun mcpResult(outcome: ToolOutcome): JSONObject {
        val image = outcome.imageJpegBase64
        val block = if (!outcome.isError && image != null) {
            JSONObject().put("type", "image").put("data", image).put("mimeType", "image/jpeg")
        } else {
            JSONObject().put("type", "text").put("text", outcome.text)
        }
        return JSONObject().put("content", JSONArray().put(block)).put("isError", outcome.isError)
    }

    private fun objectSchema(properties: JSONObject): JSONObject =
        JSONObject().put("type", "object").put("properties", properties).put("additionalProperties", false)

    private val toolDefinitions: List<Triple<String, String, JSONObject>> = listOf(
        Triple(
            "phone_status",
            "Return phone bridge status: paused, sensitive-guard, accessibility service, paired client count.",
            objectSchema(JSONObject())
        ),
        Triple(
            "phone_get_tree",
            "Return the foreground app screen tree as JSON text. Use mode='interactive' for a compact list of actionable elements with snapshot_id and ref_id. Refused when paused, foreground unknown, or sensitive.",
            objectSchema(
                JSONObject().put(
                    "mode",
                    JSONObject().put("type", "string").put("enum", JSONArray().put("full").put("interactive"))
                        .put("default", "full")
                        .put("description", "full (default) returns the complete tree; interactive returns actionable elements with snapshot_id and ref_id")
                )
            )
        ),
        Triple(
            "phone_screenshot",
            "Return a JPEG screenshot of the foreground app as MCP image content (image/jpeg). Refused when paused, foreground unknown, or sensitive. If another screenshot is already being processed, refused with retryable capture_busy; wait briefly and retry.",
            objectSchema(
                JSONObject().put(
                    "maxWidth",
                    JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 4096)
                        .put("default", 1080).put("description", "Maximum screenshot width in pixels")
                )
            )
        ),
        Triple(
            "phone_list_apps",
            "List installed launcher apps (package and label). Refused while paused.",
            objectSchema(JSONObject())
        ),
        Triple(
            "phone_list_commands",
            "List the registered commands (app maps) that phone_run_command can run, with their type (NAV or ACT).",
            objectSchema(JSONObject())
        ),
        Triple(
            "phone_get_notifications",
            "Return active notifications of non-sensitive apps. One-time codes are redacted. Requires the user to enable the notification bridge in system settings.",
            objectSchema(JSONObject())
        ),
        Triple(
            "phone_click",
            "Click an element. Give snapshot_id + ref_id (from mode='interactive'), or exactly one of node_id, resource_id, text, description, or x and y (0..1) with layout_direction (rtl or ltr). Refused with stale_ref if the snapshot or element changed. Needs phone:control and the control switch on.",
            objectSchema(
                JSONObject()
                    .put("snapshot_id", str()).put("ref_id", str())
                    .put("node_id", str()).put("resource_id", str()).put("text", str()).put("description", str())
                    .put("x", JSONObject().put("type", "number").put("minimum", 0).put("maximum", 1))
                    .put("y", JSONObject().put("type", "number").put("minimum", 0).put("maximum", 1))
                    .put("layout_direction", JSONObject().put("type", "string").put("enum", JSONArray().put("rtl").put("ltr")))
                    .put("include_post_state", postState())
            )
        ),
        Triple(
            "phone_type",
            "Type text into an editable field chosen by snapshot_id + ref_id, or node_id, resource_id, text or description. Refused for password and OTP/PIN/CVV fields.",
            objectSchema(
                JSONObject()
                    .put("snapshot_id", str()).put("ref_id", str())
                    .put("node_id", str()).put("resource_id", str()).put("text", str()).put("description", str())
                    .put("value", JSONObject().put("type", "string").put("maxLength", ControlTools.MAX_TYPE_CHARS))
                    .put("include_post_state", postState())
            ).put("required", JSONArray().put("value"))
        ),
        Triple(
            "phone_scroll",
            "Scroll the screen or the scrollable node (snapshot_id + ref_id or node_id) up, down, left or right.",
            objectSchema(
                JSONObject().put("direction", JSONObject().put("type", "string").put("enum", JSONArray().put("up").put("down").put("left").put("right")))
                    .put("snapshot_id", str()).put("ref_id", str())
                    .put("node_id", str()).put("include_post_state", postState())
            ).put("required", JSONArray().put("direction"))
        ),
        Triple(
            "phone_global_action",
            "Press a system button: back, home or recents. Nothing else is allowed.",
            objectSchema(JSONObject().put("action", JSONObject().put("type", "string").put("enum", JSONArray().put("back").put("home").put("recents"))).put("include_post_state", postState()))
                .put("required", JSONArray().put("action"))
        ),
        Triple(
            "phone_open_app",
            "Open an installed app by package name. Refused for this app and for sensitive apps.",
            objectSchema(JSONObject().put("package_name", str()).put("include_post_state", postState())).put("required", JSONArray().put("package_name"))
        ),
        Triple(
            "phone_open_url",
            "Open an https URL in the browser. Executes directly when control is enabled. Local and private addresses are refused.",
            objectSchema(JSONObject().put("url", str()).put("include_post_state", postState())).put("required", JSONArray().put("url"))
        ),
        Triple(
            "phone_wait",
            "Wait between 100 and 5000 ms.",
            objectSchema(JSONObject().put("ms", JSONObject().put("type", "integer").put("minimum", ControlTools.MIN_WAIT_MS).put("maximum", ControlTools.MAX_WAIT_MS)).put("include_post_state", postState()))
                .put("required", JSONArray().put("ms"))
        ),
        Triple(
            "phone_run_command",
            "Run a registered command from phone_list_commands. Executes directly when control is enabled. Stops at the first step that fails verification.",
            objectSchema(
                JSONObject().put("package_name", str()).put("id", str())
                    .put("params", JSONObject().put("type", "object").put("additionalProperties", JSONObject().put("type", "string").put("maxLength", 200)))
            ).put("required", JSONArray().put("package_name").put("id"))
        ),
        Triple(
            "phone_preview_command",
            "Dry run a registered command without executing anything: returns per-step states, bounds and risk, needs only phone:read, and performs no actions.",
            objectSchema(
                JSONObject().put("package_name", str()).put("id", str())
                    .put("params", JSONObject().put("type", "object").put("additionalProperties", JSONObject().put("type", "string").put("maxLength", 200)))
            ).put("required", JSONArray().put("package_name").put("id"))
        ),
        Triple(
            "phone_reply_notification",
            "Reply to a notification (key from phone_get_notifications) through its reply action. Executes directly when control is enabled.",
            objectSchema(JSONObject().put("key", str()).put("text", JSONObject().put("type", "string").put("maxLength", 500)))
                .put("required", JSONArray().put("key").put("text"))
        )
    )

    private fun str(): JSONObject = JSONObject().put("type", "string")

    /** Optional post-action state on control tools; "none" (default) keeps today's response. */
    private fun postState(): JSONObject = JSONObject().put("type", "string")
        .put("enum", JSONArray().put("none").put("summary")).put("default", "none")
        .put("description", "summary attaches post_state {package, rtl, width_px, height_px, element_count, window_changed} read after the action, or post_state_error if that read is refused; the action result itself never becomes an error")

    /** MCP tools/list definitions. Built fresh on each call (org.json objects are mutable). */
    fun definitionsJson(scopes: Set<String> = setOf(Scope.READ, Scope.CONTROL)): JSONArray {
        val out = JSONArray()
        for ((name, description, schema) in toolDefinitions) {
            // A token without phone:control is not shown the control tools at all.
            if (scopeRefusal(name, scopes) != null) continue
            // copy schema by re-serializing so callers cannot mutate shared state
            val schemaCopy = JSONObject(schema.toString())
            out.put(JSONObject().put("name", name).put("description", description).put("inputSchema", schemaCopy))
        }
        return out
    }
}
