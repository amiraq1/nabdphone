package com.amnabd.nabdphone

import org.json.JSONArray

/**
 * Pure presentation logic for the human-readable operation log (JVM-testable, no Android imports).
 * The stored log only has ts/tool/client/result; this maps them to categories, filters and
 * relative-time buckets the UI renders with Arabic string resources.
 */
object LogPresenter {
    enum class Filter { ALL, READ, CONTROL, ERRORS }
    enum class Category { READ, CONTROL, ERROR }
    enum class ResultKind { OK, REFUSED, ERROR, OTHER }

    enum class Tool {
        STATUS, GET_TREE, SCREENSHOT, LIST_APPS, LIST_COMMANDS, GET_NOTIFICATIONS,
        CLICK, TYPE, SCROLL, GLOBAL_ACTION, OPEN_APP, OPEN_URL, WAIT, RUN_COMMAND, REPLY_NOTIFICATION,
        PREVIEW_COMMAND,
        OAUTH_REGISTER, OAUTH_AUTHORIZE, OAUTH_TOKEN, HTTP_REQ,
        UNKNOWN
    }

    enum class TimeUnit { NOW, MINUTE, HOUR, DAY }
    data class RelativeTime(val unit: TimeUnit, val amount: Int)

    data class Entry(val ts: Long, val tool: String, val client: String, val result: String) {
        val toolKind: Tool get() = toolOf(tool)
        val resultKind: ResultKind get() = resultKind(result)
        val category: Category get() = categoryOf(tool, result)
    }

    private val CONTROL_TOOLS = setOf(
        "phone_click", "phone_type", "phone_scroll", "phone_global_action",
        "phone_open_app", "phone_open_url", "phone_wait", "phone_run_command",
        "phone_reply_notification"
    )

    /** Parses the stored array, newest entry first. Malformed elements are skipped, never thrown. */
    fun parse(arr: JSONArray): List<Entry> {
        val out = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                Entry(
                    ts = o.optLong("ts", 0L),
                    tool = o.optString("tool", ""),
                    client = o.optString("client", ""),
                    result = o.optString("result", "")
                )
            )
        }
        return out.sortedByDescending { it.ts }
    }

    fun toolOf(name: String): Tool = when (name) {
        "phone_status" -> Tool.STATUS
        "phone_get_tree" -> Tool.GET_TREE
        "phone_screenshot" -> Tool.SCREENSHOT
        "phone_list_apps" -> Tool.LIST_APPS
        "phone_list_commands" -> Tool.LIST_COMMANDS
        "phone_get_notifications" -> Tool.GET_NOTIFICATIONS
        "phone_click" -> Tool.CLICK
        "phone_type" -> Tool.TYPE
        "phone_scroll" -> Tool.SCROLL
        "phone_global_action" -> Tool.GLOBAL_ACTION
        "phone_open_app" -> Tool.OPEN_APP
        "phone_open_url" -> Tool.OPEN_URL
        "phone_wait" -> Tool.WAIT
        "phone_run_command" -> Tool.RUN_COMMAND
        "phone_reply_notification" -> Tool.REPLY_NOTIFICATION
        "phone_preview_command" -> Tool.PREVIEW_COMMAND
        "oauth_register" -> Tool.OAUTH_REGISTER
        "oauth_authorize" -> Tool.OAUTH_AUTHORIZE
        "oauth_token" -> Tool.OAUTH_TOKEN
        "http_req" -> Tool.HTTP_REQ
        else -> Tool.UNKNOWN
    }

    fun resultKind(result: String): ResultKind = when {
        result == "ok" || result.startsWith("ok:") || result.startsWith("ok ") -> ResultKind.OK
        result.startsWith("refused") || result == "invalid_tool" -> ResultKind.REFUSED
        result.startsWith("cmd:") -> if (result.endsWith(":ok")) ResultKind.OK else ResultKind.ERROR
        result.startsWith("preview:") -> if (result.endsWith(":preview")) ResultKind.OK else ResultKind.ERROR
        result.startsWith("error") || result.startsWith("failed") || result.contains(":error") -> ResultKind.ERROR
        else -> ResultKind.OTHER
    }

    /** Any non-success entry is an error for filtering; success is split by tool family. */
    fun categoryOf(tool: String, result: String): Category {
        if (tool == "http_req") return Category.READ
        if (resultKind(result) != ResultKind.OK) return Category.ERROR
        return if (tool in CONTROL_TOOLS) Category.CONTROL else Category.READ
    }

    /** Formats an `http_req` log entry as "<METHOD> <rawPath>" for display, or null for other tools. */
    fun formatHttpRequestLine(entry: Entry): String? {
        if (entry.toolKind != Tool.HTTP_REQ) return null
        val method = entry.client.ifBlank { "HTTP" }
        val path = entry.result.ifBlank { "/" }
        return "\u200E$method $path\u200E"
    }

    fun filter(entries: List<Entry>, filter: Filter): List<Entry> = when (filter) {
        Filter.ALL -> entries
        Filter.READ -> entries.filter { it.category == Category.READ }
        Filter.CONTROL -> entries.filter { it.category == Category.CONTROL }
        Filter.ERRORS -> entries.filter { it.category == Category.ERROR }
    }

    /** Coarse relative-time bucket; the UI picks the Arabic wording (dual/plural) per unit. */
    fun relativeTime(nowMs: Long, tsMs: Long): RelativeTime {
        val sec = (nowMs - tsMs).coerceAtLeast(0L) / 1000L
        return when {
            sec < 60 -> RelativeTime(TimeUnit.NOW, 0)
            sec < 3600 -> RelativeTime(TimeUnit.MINUTE, (sec / 60).toInt())
            sec < 86400 -> RelativeTime(TimeUnit.HOUR, (sec / 3600).toInt())
            else -> RelativeTime(TimeUnit.DAY, (sec / 86400).toInt())
        }
    }

    /** Extracts the machine reason from "refused:reason" or "refused:reason(detail)". */
    fun refusalReason(result: String): String {
        if (result == "invalid_tool") return "invalid_tool"
        return result.removePrefix("refused:").substringBefore('(').trim()
    }
}
