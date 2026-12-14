package com.amnabd.nabdphone

import org.json.JSONArray
import org.json.JSONObject

/** Dispatches read tools. Tree/screenshot MUST go through ReadPolicy; fail closed. */
object ToolsDispatcher {
    val READ_TOOLS = listOf("phone_status", "phone_get_tree", "phone_screenshot", "phone_list_apps")

    /** Returns refusal reason or null if allowed. Mirrors ReadPolicy semantics. */
    fun checkAllowed(tool: String, paused: Boolean, guardOn: Boolean, pkg: String?, extras: List<String>): String? {
        if (tool == "phone_get_tree" || tool == "phone_screenshot") {
            return ReadPolicy.refusal(paused, guardOn, pkg, extras)
        }
        if (paused && tool != "phone_status") return "paused"
        return null
    }

    /** Scope every read tool needs. phone:control will be required by control tools in phase 4. */
    fun requiredScope(tool: String): String = Scope.READ

    /** Returns "insufficient_scope" when the token does not grant what [tool] needs, else null. Fail closed. */
    fun scopeRefusal(tool: String, grantedScopes: Collection<String>): String? =
        if (requiredScope(tool) in grantedScopes) null else "insufficient_scope"

    /** Structured refusal text, the same shape the Android backend produces. */
    fun refusalText(reason: String): String =
        JSONObject().put("refused", true).put("reason", reason).toString()

    /**
     * Turns the screenshot JSON produced by the accessibility service into a tool outcome.
     * Success becomes image content; anything else (a refusal, malformed output, a missing image) is an error with no image data.
     */
    fun screenshotOutcome(serviceJson: String): ToolOutcome {
        val obj = try { JSONObject(serviceJson) } catch (e: Exception) { return ToolOutcome(true, refusalText("read_failed"), "refused:read_failed") }
        if (obj.optBoolean("refused", false)) {
            val reason = obj.optString("reason", "refused").ifBlank { "refused" }
            return ToolOutcome(true, refusalText(reason), "refused:$reason")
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
            "Return the foreground app screen tree as JSON text. Refused when paused, foreground unknown, or sensitive.",
            objectSchema(JSONObject())
        ),
        Triple(
            "phone_screenshot",
            "Return a JPEG screenshot of the foreground app as MCP image content (image/jpeg). Refused when paused, foreground unknown, or sensitive.",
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
        )
    )

    /** MCP tools/list definitions. Built fresh on each call (org.json objects are mutable). */
    fun definitionsJson(): JSONArray {
        val out = JSONArray()
        for ((name, description, schema) in toolDefinitions) {
            // copy schema by re-serializing so callers cannot mutate shared state
            val schemaCopy = JSONObject(schema.toString())
            out.put(JSONObject().put("name", name).put("description", description).put("inputSchema", schemaCopy))
        }
        return out
    }
}
