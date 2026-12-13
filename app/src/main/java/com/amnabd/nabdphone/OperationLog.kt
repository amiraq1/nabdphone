package com.amnabd.nabdphone

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Append-only operation log; NEVER stores screen content. Capped size. */
object OperationLog {
    private const val KEY = "op_log"
    private const val MAX = 200

    @Synchronized fun append(ctx: Context, tool: String, clientId: String, result: String) {
        val arr = get(ctx)
        arr.put(JSONObject().put("tool", tool).put("client", clientId).put("result", result).put("ts", System.currentTimeMillis()))
        while (arr.length() > MAX) arr.remove(0)
        Prefs.prefs(ctx).edit().putString(KEY, arr.toString()).apply()
    }

    fun get(ctx: Context): JSONArray {
        val s = Prefs.prefs(ctx).getString(KEY, "[]").orEmpty()
        return try { JSONArray(s) } catch (e: Exception) { JSONArray() }
    }
}