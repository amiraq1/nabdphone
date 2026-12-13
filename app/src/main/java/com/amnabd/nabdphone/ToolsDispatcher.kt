package com.amnabd.nabdphone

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
}