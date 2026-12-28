package com.amnabd.nabdphone

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64

/** phone:read and phone:control are separate on the consent page and again when a tool is called. */
class OAuthScopeConsentTest {
    private val redirect = "http://127.0.0.1:9999/callback"
    private val verifier = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ12"
    private var now = 5_000_000L

    private class Backend(val store: OAuthStore = OAuthStore()) : BridgeBackend, OAuthPort by store {
        val executed = mutableListOf<String>()
        override fun checkPairingCode(code: String, clientId: String, nowMs: Long): PairingCheck = PairingCheck.Ok
        override fun isPairingWindowOpen(nowMs: Long) = true
        override fun isPaused() = false
        override fun callTool(name: String, arguments: JSONObject?): ToolOutcome { executed.add(name); return ToolOutcome(false, "{}", "ok") }
        override fun logOperation(tool: String, clientId: String, result: String) {}
    }

    private val backend = Backend()
    private val router = HttpRouter(backend, { now }, registerLimitPerMinute = 1000)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun form(m: Map<String, String>) = m.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
    private fun challenge() = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
    private fun req(method: String, target: String, body: String = "", ct: String? = null, bearer: String? = null): HttpRequest {
        val h = HashMap<String, String>()
        h["Content-Type"] = ct ?: if (method == "POST" && target.startsWith("/oauth/register") || target == "/mcp") "application/json" else "application/x-www-form-urlencoded"
        if (bearer != null) h["Authorization"] = "Bearer $bearer"
        return HttpRequest(method, target, h, body.toByteArray(Charsets.UTF_8))
    }
    private fun text(r: HttpResponse) = String(r.body, Charsets.UTF_8)

    private fun register(scope: String): Pair<String, String> {
        val body = JSONObject().put("client_name", "c").put("redirect_uris", JSONArray().put(redirect)).put("scope", scope).put("token_endpoint_auth_method", "client_secret_post").toString()
        val r = router.handle(req("POST", "/oauth/register", body))
        assertEquals(text(r), 201, r.status)
        val o = JSONObject(text(r))
        return o.getString("client_id") to o.getString("client_secret")
    }

    private fun params(clientId: String, scope: String) = mapOf(
        "client_id" to clientId, "redirect_uri" to redirect, "response_type" to "code", "scope" to scope,
        "state" to "s1", "code_challenge" to challenge(), "code_challenge_method" to "S256"
    )

    private fun tokenScope(clientId: String, secret: String, requested: String, grantControl: Boolean): Pair<String, String> {
        val p = params(clientId, requested) + mapOf("pairing_code" to "424242", "action" to "approve") +
            (if (grantControl) mapOf("grant_control" to "1") else emptyMap())
        val post = router.handle(req("POST", "/oauth/authorize", form(p)))
        assertEquals(text(post), 302, post.status)
        val loc = post.headers.entries.first { it.key.equals("Location", true) }.value
        val code = HttpCore.parseParameters(loc.substringAfter('?', ""))["code"]!!
        val tok = router.handle(req("POST", "/oauth/token", form(mapOf(
            "grant_type" to "authorization_code", "code" to code, "client_id" to clientId, "client_secret" to secret,
            "redirect_uri" to redirect, "code_verifier" to verifier
        ))))
        assertEquals(text(tok), 200, tok.status)
        val o = JSONObject(text(tok))
        return o.getString("access_token") to o.getString("scope")
    }

    private fun call(token: String, tool: String): JSONObject {
        val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call")
            .put("params", JSONObject().put("name", tool)).toString()
        val r = router.handle(req("POST", "/mcp", body, bearer = token))
        assertEquals(200, r.status)
        return JSONObject(text(r)).getJSONObject("result")
    }

    @Test fun aReadOnlyRequestShowsNoControlSection() {
        val (id, _) = register("phone:read")
        val html = text(router.handle(req("GET", "/oauth/authorize?" + form(params(id, "phone:read")))))
        assertFalse(html.contains("grant_control"))
    }

    @Test fun aControlRequestShowsASeparateUncheckedOptIn() {
        val (id, _) = register("phone:read phone:control")
        val resp = router.handle(req("GET", "/oauth/authorize?" + form(params(id, "phone:read phone:control"))))
        assertEquals(200, resp.status)
        val html = text(resp)
        assertTrue(html.contains("name=\"grant_control\""))
        assertTrue(html.contains(HttpRouter.CONTROL_SCOPE_TITLE))
        val box = html.substring(html.indexOf("<input type=\"checkbox\""), html.indexOf(">", html.indexOf("<input type=\"checkbox\"")))
        assertFalse("must not be pre-ticked", box.contains("checked"))
    }

    @Test fun withoutTheCheckboxTheTokenIsReadOnly() {
        val (id, secret) = register("phone:read phone:control")
        val (_, scope) = tokenScope(id, secret, "phone:read phone:control", grantControl = false)
        assertEquals("phone:read", scope)
    }

    @Test fun withTheCheckboxTheTokenGetsControl() {
        val (id, secret) = register("phone:read phone:control")
        val (_, scope) = tokenScope(id, secret, "phone:read phone:control", grantControl = true)
        assertEquals(setOf("phone:read", "phone:control"), Scope.parse(scope).toSet())
    }

    @Test fun theCheckboxAloneCannotAddControlThatWasNotRequested() {
        val (id, secret) = register("phone:read")
        val (_, scope) = tokenScope(id, secret, "phone:read", grantControl = true)
        assertEquals("phone:read", scope)
    }

    @Test fun aClientCannotRequestMoreThanItRegisteredFor() {
        val (id, _) = register("phone:read")
        val resp = router.handle(req("GET", "/oauth/authorize?" + form(params(id, "phone:read phone:control"))))
        assertEquals(302, resp.status)
        val loc = resp.headers.entries.first { it.key.equals("Location", true) }.value
        assertEquals("invalid_scope", HttpCore.parseParameters(loc.substringAfter('?', ""))["error"])
    }

    @Test fun aControlOnlyRequestStillGetsRead() {
        val (id, secret) = register("phone:control")
        val (_, scope) = tokenScope(id, secret, "phone:control", grantControl = true)
        assertTrue(Scope.parse(scope).containsAll(listOf("phone:read", "phone:control")))
    }

    @Test fun aReadOnlyTokenIsRefusedForEveryControlTool() {
        val (id, secret) = register("phone:read phone:control")
        val (token, _) = tokenScope(id, secret, "phone:read phone:control", grantControl = false)
        for (tool in ToolsDispatcher.CONTROL_TOOLS) {
            val r = call(token, tool)
            assertTrue(tool, r.getBoolean("isError"))
            assertEquals(tool, "insufficient_scope", JSONObject(r.getJSONArray("content").getJSONObject(0).getString("text")).getString("reason"))
        }
        assertTrue("no control tool reached the backend", backend.executed.isEmpty())
    }

    @Test fun aReadOnlyTokenStillRunsReadTools() {
        val (id, secret) = register("phone:read")
        val (token, _) = tokenScope(id, secret, "phone:read", grantControl = false)
        for (tool in ToolsDispatcher.READ_TOOLS) assertFalse(tool, call(token, tool).getBoolean("isError"))
    }

    @Test fun aControlTokenReachesControlTools() {
        val (id, secret) = register("phone:read phone:control")
        val (token, _) = tokenScope(id, secret, "phone:read phone:control", grantControl = true)
        assertFalse(call(token, "phone_click").getBoolean("isError"))
        assertTrue(backend.executed.contains("phone_click"))
    }

    @Test fun toolsListHidesControlToolsFromReadOnlyTokens() {
        val (id, secret) = register("phone:read phone:control")
        fun names(token: String): Set<String> {
            val r = router.handle(req("POST", "/mcp", """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""", bearer = token))
            val arr = JSONObject(text(r)).getJSONObject("result").getJSONArray("tools")
            return (0 until arr.length()).map { arr.getJSONObject(it).getString("name") }.toSet()
        }
        val readOnly = names(tokenScope(id, secret, "phone:read phone:control", false).first)
        assertEquals(ToolsDispatcher.READ_TOOLS.toSet(), readOnly)
        val (id2, secret2) = register("phone:read phone:control")
        val full = names(tokenScope(id2, secret2, "phone:read phone:control", true).first)
        assertEquals(ToolsDispatcher.ALL_TOOLS.toSet(), full)
    }

    @Test fun everyControlToolRequiresControlAndEveryReadToolRequiresRead() {
        for (t in ToolsDispatcher.CONTROL_TOOLS) assertEquals(t, Scope.CONTROL, ToolsDispatcher.requiredScope(t))
        for (t in ToolsDispatcher.READ_TOOLS) assertEquals(t, Scope.READ, ToolsDispatcher.requiredScope(t))
        for (t in listOf("phone_click", "phone_type", "phone_scroll", "phone_global_action", "phone_open_app", "phone_open_url", "phone_wait",
            "phone_run_command", "phone_reply_notification")) assertTrue(t, t in ToolsDispatcher.CONTROL_TOOLS)
        for (t in listOf("phone_list_commands", "phone_get_notifications")) assertTrue(t, t in ToolsDispatcher.READ_TOOLS)
    }

    @Test fun approvalFloodMapsTo429() {
        val b = object : BridgeBackend by backend {
            override fun callTool(name: String, arguments: JSONObject?) = ToolOutcome(true, "{}", "refused:approval_flood")
            override fun callTool(name: String, arguments: JSONObject?, call: CallContext) = callTool(name, arguments)
        }
        val out = McpProtocol.handleText(
            """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"phone_open_url"}}""", "c", b,
            setOf(Scope.READ, Scope.CONTROL)
        )
        assertEquals(429, out.httpStatus)
    }
}