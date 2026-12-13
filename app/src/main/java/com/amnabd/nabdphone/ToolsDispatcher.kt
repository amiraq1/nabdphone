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
            "Return a JPEG screenshot of the foreground app as base64 JSON text. Refused when paused, foreground unknown, or sensitive.",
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
