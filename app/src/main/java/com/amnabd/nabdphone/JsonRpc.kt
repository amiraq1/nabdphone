package com.amnabd.nabdphone

import org.json.JSONArray
import org.json.JSONObject

/** Minimal JSON-RPC 2.0 request parsing + response helpers. */
object JsonRpc {
    data class Request(val id: Any?, val method: String, val params: JSONObject?)

    fun parse(body: String): Request? {
        return try {
            val o = JSONObject(body)
            if (o.optString("jsonrpc") != "2.0") return null
            val method = o.optString("method")
            if (method.isBlank()) return null
            Request(o.opt("id"), method, o.optJSONObject("params"))
        } catch (e: Exception) {
            null
        }
    }

    fun error(id: Any?, code: Int, message: String): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL)
            .put("error", JSONObject().put("code", code).put("message", message))

    fun result(id: Any?, result: Any): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL).put("result", result)

    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603
}