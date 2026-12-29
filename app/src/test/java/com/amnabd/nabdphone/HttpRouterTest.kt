package com.amnabd.nabdphone

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64

/** Fake backend: in-memory OAuthStore + scripted pairing/tool behaviour. */
private class FakeBackend(val store: OAuthStore = OAuthStore()) : BridgeBackend {
    var pairingCode = "424242"
    var pairingExpired = false
    /** Existing tests assume an open window; window tests switch this off and drive [window] with the clock. */
    var windowForcedOpen = true
    val window = PairingWindowController(MemoryWindowStore())
    var pairingUnavailable = false
    /** The real PairingGate over in-memory state, so claim/exchange atomicity mirrors Android. */
    val pairingStore = MemoryPairingStateStore()
    val gate = PairingGate(
        store = pairingStore,
        invalidatePendingCodes = { store.invalidatePendingAuthorizationCodes() },
        closeWindow = { window.close() },
        burnCode = { pairingExpired = true }
    )
    val pairingClaim: PairingClaim? get() = gate.currentState()?.claim
    val limiter = PairingRateLimiter()
    val logs = java.util.Collections.synchronizedList(mutableListOf<Triple<String, String, String>>())

    init {
        gate.openSession(1_000L)
    }

    override fun registerClient(
        name: String?, redirectUris: List<String>, scope: String?, nowMs: Long,
        tokenEndpointAuthMethod: String?
    ) = store.registerClient(name, redirectUris, scope, nowMs, tokenEndpointAuthMethod)

    override fun createAuthorizationCode(clientId: String, redirectUri: String, scope: String, codeChallenge: String, nowMs: Long, pairingSessionId: String?) =
        store.createAuthorizationCode(clientId, redirectUri, scope, codeChallenge, nowMs, pairingSessionId)

    override fun exchangeAuthorizationCode(code: String, clientId: String?, redirectUri: String?, codeVerifier: String?, clientSecret: String?, nowMs: Long, clientAuthMethod: String?) =
        store.exchangeAuthorizationCode(code, clientId, redirectUri, codeVerifier, clientSecret, nowMs, clientAuthMethod)

    override fun exchangeAuthorizationCodeAndCompletePairing(code: String, clientId: String?, redirectUri: String?, codeVerifier: String?, clientSecret: String?, nowMs: Long, clientAuthMethod: String?): TokenOutcome =
        gate.exchangeAndComplete(
            clientId = clientId,
            codePairingSession = { store.authorizationCodePairingSession(code) },
            invalidateCode = { store.invalidateAuthorizationCode(code) }
        ) { store.exchangeAuthorizationCode(code, clientId, redirectUri, codeVerifier, clientSecret, nowMs, clientAuthMethod) }

    /** Mirrors AndroidBridgeBackend: check + claim + bound code creation under the gate lock. */
    override fun approvePairingAndCreateCode(
        pairingCode: String, clientId: String, redirectUri: String, scope: String,
        codeChallenge: String, nowMs: Long
    ): PairingApproval = synchronized(gate.lock) {
        when (val check = checkPairingCode(pairingCode, clientId, nowMs)) {
            is PairingCheck.Ok -> PairingApproval.Created(
                store.createAuthorizationCode(clientId, redirectUri, scope, codeChallenge, nowMs, gate.currentState()?.sessionId)
            )
            else -> PairingApproval.Refused(check)
        }
    }

    override fun rotateRefreshToken(refreshToken: String, clientId: String?, clientSecret: String?, nowMs: Long, clientAuthMethod: String?) =
        store.rotateRefreshToken(refreshToken, clientId, clientSecret, nowMs, clientAuthMethod)

    override fun validateAccessToken(token: String, nowMs: Long) = store.validateAccessToken(token, nowMs)
    override fun revokeToken(token: String, clientId: String?, clientSecret: String?, clientAuthMethod: String?) =
        store.revokeToken(token, clientId, clientSecret, clientAuthMethod)

    override fun revokeAll() {
        synchronized(gate.lock) {
            store.revokeAll()
            gate.cancelSession(invalidatePending = false, burn = true)
        }
    }
    override fun listClients() = store.listClients()
    override fun clientCount() = store.clientCount()

    override fun checkPairingCode(code: String, clientId: String, nowMs: Long): PairingCheck {
        synchronized(gate.lock) {
            if (pairingExpired) return PairingCheck.Expired
            if (pairingUnavailable) return PairingCheck.Unavailable
            if (limiter.isLocked(nowMs)) return PairingCheck.Locked(limiter.remainingLockoutMs(nowMs))
            // Same normalization the real backend applies (PairingCodes.matches).
            return if (PairingDigits.normalize(code) == PairingDigits.normalize(pairingCode)) {
                val result = gate.claim(clientId)
                if (result == PairingCheck.Ok) limiter.recordSuccess()
                result
            } else if (limiter.recordFailure(nowMs)) {
                PairingCheck.Locked(limiter.remainingLockoutMs(nowMs))
            } else {
                PairingCheck.Invalid
            }
        }
    }

    override fun isPairingWindowOpen(nowMs: Long): Boolean = windowForcedOpen || window.isOpen(nowMs)

    /**
     * Simulates «رمز جديد»: a fresh session (new UUID) that cancels the previous attempt —
     * pending authorization codes are invalidated and the old claim dies.
     */
    fun rotatePairingCode(newIssuedAtMs: Long) {
        gate.openSession(newIssuedAtMs)
        pairingExpired = false
    }

    override fun isPaused() = false

    override fun callTool(name: String, arguments: JSONObject?): ToolOutcome = when (name) {
        "phone_status" -> ToolOutcome(false, "{\"paused\":false}", "ok")
        "phone_get_tree" -> ToolOutcome(false, "{\"tree\":true}", "ok")
        "phone_screenshot" -> ToolOutcome(true, "{\"refused\":true,\"reason\":\"sensitive_app\"}", "refused:sensitive_app")
        "phone_list_apps" -> ToolOutcome(false, "{\"apps\":[]}", "ok")
        else -> ToolOutcome(true, "{}", "invalid_tool")
    }

    override fun logOperation(tool: String, clientId: String, result: String) {
        logs.add(Triple(tool, clientId, result))
    }
}

class HttpRouterTest {
    private val redirect = "http://127.0.0.1:9999/callback"
    private val verifier = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ12"
    private var now = 5_000_000L

    private fun challengeFor(v: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(v.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(d)
    }

    /** Adds the Content-Type a well-behaved client sends for POSTs unless the test sets one. */
    private fun req(method: String, target: String, body: String = "", headers: Map<String, String> = emptyMap()): HttpRequest {
        val h = headers.toMutableMap()
        if (method == "POST" && h.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
            h["Content-Type"] = if (target.substringBefore('?') in setOf("/mcp", "/oauth/register")) "application/json"
            else "application/x-www-form-urlencoded"
        }
        return HttpRequest(method, target, h, body.toByteArray(Charsets.UTF_8))
    }

    private fun form(map: Map<String, String>): String =
        map.entries.joinToString("&") { (k, v) -> "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}" }

    private fun json(resp: HttpResponse): JSONObject =
        JSONObject(String(resp.body, Charsets.UTF_8))

    private fun text(resp: HttpResponse): String = String(resp.body, Charsets.UTF_8)

    private fun newRouter(backend: FakeBackend = FakeBackend()): Pair<FakeBackend, HttpRouter> {
        val router = HttpRouter(backend, { now }, registerLimitPerMinute = 1000)
        return backend to router
    }

    private fun register(router: HttpRouter, name: String = "TestClient", scope: String = "phone:read"): Pair<String, String> {
        val body = JSONObject()
            .put("client_name", name)
            .put("redirect_uris", org.json.JSONArray().put(redirect))
            .put("scope", scope)
            .put("token_endpoint_auth_method", "client_secret_post")
            .toString()
        val resp = router.handle(req("POST", "/oauth/register", body))
        assertEquals(201, resp.status)
        val obj = json(resp)
        return obj.getString("client_id") to obj.getString("client_secret")
    }

    private fun authorizeQuery(clientId: String, scope: String = "phone:read", challenge: String = challengeFor(verifier)): String =
        "/oauth/authorize?" + form(
            mapOf(
                "client_id" to clientId,
                "redirect_uri" to redirect,
                "response_type" to "code",
                "scope" to scope,
                "state" to "state-1",
                "code_challenge" to challenge,
                "code_challenge_method" to "S256"
            )
        )

    private fun authorizeCode(router: HttpRouter, clientId: String): String {
        val post = router.handle(
            req(
                "POST", "/oauth/authorize",
                form(
                    mapOf(
                        "client_id" to clientId,
                        "redirect_uri" to redirect,
                        "response_type" to "code",
                        "scope" to "phone:read",
                        "state" to "state-1",
                        "code_challenge" to challengeFor(verifier),
                        "code_challenge_method" to "S256",
                        "pairing_code" to "424242",
                        "action" to "approve"
                    )
                )
            )
        )
        assertEquals(302, post.status)
        val location = post.headers.entries.first { it.key.equals("Location", true) }.value
        val params = HttpCore.parseParameters(location.substringAfter('?', ""))
        assertEquals("state-1", params["state"])
        return params.getValue("code")
    }

    private fun tokenPair(router: HttpRouter, clientId: String, secret: String?): Pair<String, String> {
        val code = authorizeCode(router, clientId)
        val formMap = mutableMapOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to redirect,
            "code_verifier" to verifier,
            "client_id" to clientId
        )
        if (secret != null) formMap["client_secret"] = secret
        val resp = router.handle(req("POST", "/oauth/token", form(formMap)))
        assertEquals(200, resp.status)
        val obj = json(resp)
        assertEquals("Bearer", obj.getString("token_type"))
        assertEquals("no-store", resp.headers.entries.first { it.key.equals("Cache-Control", true) }.value)
        return obj.getString("access_token") to obj.getString("refresh_token")
    }

    private fun mcpCall(router: HttpRouter, token: String?, body: String): HttpResponse {
        val headers = if (token == null) emptyMap() else mapOf("Authorization" to "Bearer $token")
        return router.handle(req("POST", "/mcp", body, headers))
    }

    @Test fun discoveryAdvertisesLoopbackEndpoints() {
        val (_, router) = newRouter()
        val resp = router.handle(req("GET", "/.well-known/oauth-authorization-server"))
        assertEquals(200, resp.status)
        val obj = json(resp)
        assertEquals("http://127.0.0.1:8765", obj.getString("issuer"))
        assertEquals("http://127.0.0.1:8765/oauth/token", obj.getString("token_endpoint"))
        assertTrue(obj.getJSONArray("scopes_supported").toString().contains("phone:control"))
        // Public clients ("none" + PKCE) are supported: many MCP clients implement only that flow.
        val methods = obj.getJSONArray("token_endpoint_auth_methods_supported").toString()
        assertTrue(methods.contains("\"none\""))
        assertTrue(methods.contains("client_secret_post"))
        assertTrue(methods.contains("client_secret_basic"))
        val pr = router.handle(req("GET", "/.well-known/oauth-protected-resource"))
        assertEquals("http://127.0.0.1:8765/mcp", json(pr).getString("resource"))
    }

    @Test fun registerScopeRefusalAndBadRedirect() {
        val (_, router) = newRouter()
        val badScope = router.handle(
            req("POST", "/oauth/register", JSONObject().put("redirect_uris", org.json.JSONArray().put(redirect)).put("scope", "phone:root").toString())
        )
        assertEquals(400, badScope.status)
        assertEquals("invalid_scope", json(badScope).getString("error"))

        val badRedirect = router.handle(
            req("POST", "/oauth/register", JSONObject().put("redirect_uris", org.json.JSONArray().put("http://127.0.0.1:9999/cb#x")).toString())
        )
        assertEquals(400, badRedirect.status)
        assertEquals("invalid_redirect_uri", json(badRedirect).getString("error"))
    }

    @Test fun authorizeValidationNeverRedirectsToUntrustedUri() {
        val (backend, router) = newRouter()
        val (clientId, _) = register(router)

        // Unknown client: error page, no Location.
        val unknown = router.handle(req("GET", authorizeQuery("no-such-client")))
        assertEquals(400, unknown.status)
        assertTrue(unknown.headers.entries.none { it.key.equals("Location", true) })

        // Unregistered redirect_uri: error page, no Location.
        val evil = router.handle(
            req(
                "GET",
                "/oauth/authorize?" + form(
                    mapOf(
                        "client_id" to clientId,
                        "redirect_uri" to "http://127.0.0.1:9999/evil",
                        "response_type" to "code",
                        "code_challenge" to challengeFor(verifier),
                        "code_challenge_method" to "S256"
                    )
                )
            )
        )
        assertEquals(400, evil.status)
        assertTrue(evil.headers.entries.none { it.key.equals("Location", true) })

        // Trusted redirect but a client registered for read only asks for phone:control: invalid_scope + state.
        val control = router.handle(req("GET", authorizeQuery(clientId, scope = "phone:control")))
        assertEquals(302, control.status)
        val loc = control.headers.entries.first { it.key.equals("Location", true) }.value
        val params = HttpCore.parseParameters(loc.substringAfter('?', ""))
        assertEquals("invalid_scope", params["error"])
        assertEquals("state-1", params["state"])

        // Missing PKCE method: redirect invalid_request.
        val noPkce = router.handle(
            req(
                "GET",
                "/oauth/authorize?" + form(
                    mapOf(
                        "client_id" to clientId,
                        "redirect_uri" to redirect,
                        "response_type" to "code",
                        "state" to "s2"
                    )
                )
            )
        )
        assertEquals(302, noPkce.status)
        val pkceParams = HttpCore.parseParameters(
            noPkce.headers.entries.first { it.key.equals("Location", true) }.value.substringAfter('?', "")
        )
        assertEquals("invalid_request", pkceParams["error"])

        assertEquals(1, backend.clientCount())
    }

    @Test fun consentPageEscapesClientNameAndShowsScope() {
        val (_, router) = newRouter()
        val (clientId, _) = register(router, name = "<script>alert(1)</script>")
        val resp = router.handle(req("GET", authorizeQuery(clientId)))
        assertEquals(200, resp.status)
        val page = text(resp)
        assertTrue(page.contains("phone:read"))
        assertTrue(page.contains("pairing_code"))
        assertFalse(page.contains("<script>alert(1)</script>"))
        assertTrue(page.contains("&lt;script&gt;"))
    }

    @Test fun consentWrongPairingThenCorrectIssuesCode() {
        val (backend, router) = newRouter()
        val (clientId, _) = register(router)
        val base = mutableMapOf(
            "client_id" to clientId,
            "redirect_uri" to redirect,
            "response_type" to "code",
            "scope" to "phone:read",
            "state" to "state-1",
            "code_challenge" to challengeFor(verifier),
            "code_challenge_method" to "S256",
            "action" to "approve"
        )
        val wrong = router.handle(req("POST", "/oauth/authorize", form(base + ("pairing_code" to "000000"))))
        assertEquals(403, wrong.status)
        assertTrue(text(wrong).contains("غير صحيح"))
        assertFalse(text(wrong).contains("000000"))

        val ok = router.handle(req("POST", "/oauth/authorize", form(base + ("pairing_code" to "424242"))))
        assertEquals(302, ok.status)
        assertEquals(1, backend.clientCount())
    }

    @Test fun tokenExchangeWrongVerifierFails() {
        val (_, router) = newRouter()
        val (clientId, secret) = register(router)
        val code = authorizeCode(router, clientId)
        val resp = router.handle(
            req(
                "POST", "/oauth/token",
                form(
                    mapOf(
                        "grant_type" to "authorization_code",
                        "code" to code,
                        "redirect_uri" to redirect,
                        "code_verifier" to "wrongwrongwrongwrongwrongwrongwrongwrong12",
                        "client_id" to clientId,
                        "client_secret" to secret
                    )
                )
            )
        )
        assertEquals(400, resp.status)
        assertEquals("invalid_grant", json(resp).getString("error"))
    }

    @Test fun mcpRequiresBearerAndServesInitializeToolsAndCall() {
        val (backend, router) = newRouter()
        val (clientId, secret) = register(router)
        val (access, _) = tokenPair(router, clientId, secret)

        // No bearer -> 401 with WWW-Authenticate.
        val unauth = mcpCall(router, null, """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
        assertEquals(401, unauth.status)
        assertTrue(unauth.headers.entries.any { it.key.equals("WWW-Authenticate", true) })
        assertEquals(-32001, json(unauth).getJSONObject("error").getInt("code"))

        // initialize negotiates a supported protocol version.
        val init = mcpCall(
            router, access,
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}"""
        )
        assertEquals(200, init.status)
        val initResult = json(init).getJSONObject("result")
        assertEquals("2025-03-26", initResult.getString("protocolVersion"))
        assertEquals("nabdphone", initResult.getJSONObject("serverInfo").getString("name"))

        // Unknown requested version falls back to latest supported.
        val init2 = mcpCall(router, access, """{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2099-01-01"}}""")
        assertEquals("2025-06-18", json(init2).getJSONObject("result").getString("protocolVersion"))

        // Notification -> 202 empty.
        val notif = mcpCall(router, access, """{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        assertEquals(202, notif.status)
        assertEquals(0, notif.body.size)

        // tools/list -> exactly the read tools (the token has phone:read only).
        val list = mcpCall(router, access, """{"jsonrpc":"2.0","id":3,"method":"tools/list"}""")
        val tools = json(list).getJSONObject("result").getJSONArray("tools")
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }.toSet()
        assertEquals(ToolsDispatcher.READ_TOOLS.toSet(), names)

        // tools/call phone_status wraps backend text as MCP text content.
        val call = mcpCall(
            router, access,
            """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"phone_status","arguments":{}}}"""
        )
        val result = json(call).getJSONObject("result")
        assertFalse(result.getBoolean("isError"))
        assertEquals("{\"paused\":false}", result.getJSONArray("content").getJSONObject(0).getString("text"))

        // Refusal surfaces as isError tool result, and is logged.
        val refused = mcpCall(
            router, access,
            """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"phone_screenshot","arguments":{"maxWidth":800}}}"""
        )
        assertTrue(json(refused).getJSONObject("result").getBoolean("isError"))
        assertTrue(backend.logs.any { it.first == "phone_screenshot" && it.third == "refused:sensitive_app" && it.second == clientId })

        // Unknown tool -> JSON-RPC invalid params.
        val unknownTool = mcpCall(
            router, access,
            """{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"phone_tap","arguments":{}}}"""
        )
        assertEquals(-32602, json(unknownTool).getJSONObject("error").getInt("code"))

        // Unknown method -> method not found; malformed JSON -> parse error with id null.
        val unknownMethod = mcpCall(router, access, """{"jsonrpc":"2.0","id":7,"method":"resources/list"}""")
        assertEquals(-32601, json(unknownMethod).getJSONObject("error").getInt("code"))
        val malformed = mcpCall(router, access, "{not json")
        assertEquals(400, malformed.status)
        assertEquals(-32700, json(malformed).getJSONObject("error").getInt("code"))
        assertTrue(json(malformed).isNull("id"))

        // GET /mcp -> 405 (stateless server offers no SSE stream).
        assertEquals(405, router.handle(req("GET", "/mcp", headers = mapOf("Authorization" to "Bearer $access"))).status)
    }

    @Test fun refreshRotationViaTokenEndpointAndReuseDetection() {
        val (_, router) = newRouter()
        val (clientId, secret) = register(router)
        val (access1, refresh1) = tokenPair(router, clientId, secret)

        val rotatedResp = router.handle(
            req(
                "POST", "/oauth/token",
                form(mapOf("grant_type" to "refresh_token", "refresh_token" to refresh1, "client_id" to clientId, "client_secret" to secret))
            )
        )
        assertEquals(200, rotatedResp.status)
        val access2 = json(rotatedResp).getString("access_token")
        assertNotEquals(access1, access2)
        assertEquals(200, mcpCall(router, access2, """{"jsonrpc":"2.0","id":1,"method":"ping"}""").status)

        // Reusing the rotated-away refresh token revokes the family.
        val reuse = router.handle(
            req(
                "POST", "/oauth/token",
                form(mapOf("grant_type" to "refresh_token", "refresh_token" to refresh1, "client_id" to clientId, "client_secret" to secret))
            )
        )
        assertEquals(400, reuse.status)
        assertEquals("invalid_grant", json(reuse).getString("error"))
        assertEquals(401, mcpCall(router, access2, """{"jsonrpc":"2.0","id":2,"method":"ping"}""").status)
    }

    @Test fun expiredTokenAndRevokeAllFailClosed() {
        val (backend, router) = newRouter()
        val (clientId, secret) = register(router)
        val (access, _) = tokenPair(router, clientId, secret)
        assertEquals(200, mcpCall(router, access, """{"jsonrpc":"2.0","id":1,"method":"ping"}""").status)

        now += TokenExpiry.ACCESS_TTL_MS + 1
        assertEquals(401, mcpCall(router, access, """{"jsonrpc":"2.0","id":2,"method":"ping"}""").status)

        // Fresh token at the advanced clock, then Revoke All kills client+token. Re-authorizing
        // needs a fresh pairing code: the first one was burned when its tokens were issued.
        backend.rotatePairingCode(now)
        val (access2, _) = tokenPair(router, clientId, secret)
        assertEquals(200, mcpCall(router, access2, """{"jsonrpc":"2.0","id":3,"method":"ping"}""").status)
        backend.revokeAll()
        assertEquals(0, backend.clientCount())
        assertEquals(401, mcpCall(router, access2, """{"jsonrpc":"2.0","id":4,"method":"ping"}""").status)
    }

    @Test fun revokeEndpointRevokesAccessToken() {
        val (_, router) = newRouter()
        val (clientId, secret) = register(router)
        val (access, _) = tokenPair(router, clientId, secret)
        assertEquals(200, mcpCall(router, access, """{"jsonrpc":"2.0","id":1,"method":"ping"}""").status)
        val revoked = router.handle(
            req(
                "POST", "/oauth/revoke",
                form(mapOf("token" to access, "client_id" to clientId, "client_secret" to secret))
            )
        )
        assertEquals(200, revoked.status)
        assertEquals(401, mcpCall(router, access, """{"jsonrpc":"2.0","id":2,"method":"ping"}""").status)
    }

    @Test fun rejectsNonLoopbackHostHeader() {
        val (_, router) = newRouter()
        val ok = router.handle(
            req("GET", "/.well-known/oauth-authorization-server", headers = mapOf("Host" to "127.0.0.1:8765"))
        )
        assertEquals(200, ok.status)

        val evil = router.handle(
            req("GET", "/.well-known/oauth-authorization-server", headers = mapOf("Host" to "evil.example"))
        )
        assertEquals(400, evil.status)
        assertEquals("invalid_host", json(evil).getString("error"))

        // A lookalike name must not pass the loopback check.
        val lookalike = router.handle(
            req("GET", "/.well-known/oauth-authorization-server", headers = mapOf("Host" to "127.0.0.1.evil.example:8765"))
        )
        assertEquals(400, lookalike.status)
    }

    @Test fun tokenEndpointRequiresIssuedClientSecret() {
        val (_, router) = newRouter()
        val (clientId, _) = register(router)
        val code = authorizeCode(router, clientId)
        val resp = router.handle(
            req(
                "POST", "/oauth/token",
                form(
                    mapOf(
                        "grant_type" to "authorization_code",
                        "code" to code,
                        "redirect_uri" to redirect,
                        "code_verifier" to verifier,
                        "client_id" to clientId
                    )
                )
            )
        )
        assertEquals(401, resp.status)
        assertEquals("invalid_client", json(resp).getString("error"))
    }

    // ---------- Phase A hardening: Origin / Sec-Fetch-Site / Content-Type / CSP ----------

    private val regBody get() = JSONObject().put("redirect_uris", org.json.JSONArray().put(redirect)).toString()

    @Test fun foreignOriginOnlyRefusedOnConsentSubmit() {
        // API endpoints are gated by secrets (PKCE code, pairing window, bearer token),
        // so a browser-based MCP client's own Origin must not break them; only the
        // consent form POST is a CSRF surface and stays strict.
        val (_, router) = newRouter()
        val foreign = mapOf("Origin" to "https://agent.example")
        assertEquals(201, router.handle(req("POST", "/oauth/register", regBody, foreign)).status)
        assertEquals(200, router.handle(req("GET", "/.well-known/oauth-authorization-server", headers = foreign)).status)
        assertEquals(401, router.handle(req("POST", "/mcp", "{}", foreign)).status) // reaches auth
        assertEquals(400, router.handle(req("POST", "/oauth/token", "grant_type=x", foreign)).status) // reaches grant check
        assertEquals(403, router.handle(req("POST", "/oauth/authorize", "client_id=x", foreign)).status)
        // Opaque origin from in-app webviews rendering the consent page is accepted.
        assertEquals(400, router.handle(req("POST", "/oauth/authorize", "client_id=x", mapOf("Origin" to "null"))).status)
    }

    @Test fun loopbackOriginAndNoOriginAreAccepted() {
        val (_, router) = newRouter()
        assertEquals(201, router.handle(req("POST", "/oauth/register", regBody)).status)
        assertEquals(201, router.handle(req("POST", "/oauth/register", regBody, mapOf("Origin" to "http://127.0.0.1:8765"))).status)
        assertEquals(201, router.handle(req("POST", "/oauth/register", regBody, mapOf("Origin" to "http://localhost:8765"))).status)
    }

    @Test fun crossSiteFetchRefusedOnStateChangingPaths() {
        val (_, router) = newRouter()
        val cross = mapOf("Sec-Fetch-Site" to "cross-site")
        assertEquals(403, router.handle(req("POST", "/oauth/register", regBody, cross)).status)
        assertEquals(403, router.handle(req("POST", "/oauth/token", "grant_type=x", cross)).status)
        assertEquals(403, router.handle(req("POST", "/oauth/revoke", "token=x", cross)).status)
        assertEquals(403, router.handle(req("POST", "/mcp", "{}", cross)).status)
        assertEquals(403, router.handle(req("POST", "/oauth/authorize", "client_id=x", cross)).status)
        // same-origin / none / same-site are not refused by this check
        for (site in listOf("same-origin", "none", "same-site")) {
            assertEquals(201, router.handle(req("POST", "/oauth/register", regBody, mapOf("Sec-Fetch-Site" to site))).status)
        }
        // The consent page itself is reached by navigation from the MCP client, so GET stays open.
        val (_, r2) = newRouter()
        val (clientId, _) = register(r2)
        assertEquals(200, r2.handle(req("GET", authorizeQuery(clientId), headers = cross)).status)
    }

    @Test fun consentPageNavigationWithForeignOriginIsOpenButPostStaysStrict() {
        // Regression: the Origin check refused GET /oauth/authorize when the user was sent to
        // the consent page from an MCP client's own origin, so pairing could not even start.
        val (_, router) = newRouter()
        val (clientId, _) = register(router)
        val foreign = mapOf("Origin" to "https://agent.example")
        assertEquals(200, router.handle(req("GET", authorizeQuery(clientId), headers = foreign)).status)
        // The state-changing consent POST from a foreign origin is still refused.
        assertEquals(403, router.handle(req("POST", "/oauth/authorize", "client_id=$clientId", foreign)).status)
        // Discovery is public metadata: a foreign Origin GET is fine.
        assertEquals(200, router.handle(req("GET", "/.well-known/oauth-protected-resource", headers = foreign)).status)
    }

    @Test fun contentTypeIsEnforcedAndNeverCorsPermissive() {
        val (_, router) = newRouter()
        val rpc = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
        fun post(path: String, body: String, type: String?) = router.handle(
            HttpRequest("POST", path, if (type == null) emptyMap() else mapOf("Content-Type" to type), body.toByteArray())
        )
        for (path in listOf("/mcp", "/oauth/register")) {
            assertEquals(path, 415, post(path, regBody, "text/plain").status)
            assertEquals(path, 415, post(path, regBody, null).status)
            assertEquals(path, 415, post(path, regBody, "application/x-www-form-urlencoded").status)
        }
        for (path in listOf("/oauth/token", "/oauth/revoke", "/oauth/authorize")) {
            assertEquals(path, 415, post(path, "a=b", "text/plain").status)
            assertEquals(path, 415, post(path, "a=b", "application/json").status)
            assertEquals(path, 415, post(path, "a=b", null).status)
        }
        // Standard media types, with parameters and any case, still work.
        assertEquals(201, post("/oauth/register", regBody, "application/json; charset=utf-8").status)
        assertEquals(401, post("/mcp", rpc, "Application/JSON").status) // reaches auth
        assertEquals(400, post("/oauth/token", "grant_type=bogus", "application/x-www-form-urlencoded; charset=UTF-8").status)
        val resp = post("/oauth/register", regBody, "application/json")
        assertTrue(resp.headers.keys.none { it.startsWith("Access-Control-", ignoreCase = true) })
    }

    @Test fun malformedFramingIs400() {
        val (_, router) = newRouter()
        val bad = HttpRequest("POST", "/oauth/register", mapOf("Content-Type" to "application/json"), ByteArray(0), malformed = true)
        assertEquals(400, router.handle(bad).status)
    }

    @Test fun consentPageCspAllowsOnlySelfAndTheValidatedRedirectOrigin() {
        val (_, router) = newRouter()
        val (clientId, _) = register(router)
        val resp = router.handle(req("GET", authorizeQuery(clientId)))
        assertEquals(200, resp.status)
        val csp = resp.headers.entries.first { it.key.equals("Content-Security-Policy", true) }.value
        assertEquals(
            "default-src 'none'; style-src 'unsafe-inline'; form-action 'self' http://127.0.0.1:9999; frame-ancestors 'none'",
            csp
        )
        assertEquals("DENY", resp.headers["X-Frame-Options"])
        // Error pages (unknown client) get no extra origin.
        val err = router.handle(req("GET", authorizeQuery("no-such-client")))
        val errCsp = err.headers.entries.first { it.key.equals("Content-Security-Policy", true) }.value
        assertTrue(errCsp.contains("form-action 'self';"))
        assertTrue(errCsp.contains("frame-ancestors 'none'"))
    }

    @Test fun cspOriginIsStrictlySanitised() {
        val (_, router) = newRouter()
        assertEquals("http://127.0.0.1:9999", router.cspOrigin("http://127.0.0.1:9999/cb?x=1"))
        assertEquals("https://app.example", router.cspOrigin("https://app.example/cb"))
        assertEquals("http://[::1]:8080", router.cspOrigin("http://[::1]:8080/cb"))
        assertNull(router.cspOrigin("javascript:alert(1)"))
        assertNull(router.cspOrigin("com.example.app:/cb"))
        assertNull(router.cspOrigin("https://a.example;script-src *"))
        assertNull(router.cspOrigin("not a uri"))
    }

    @Test fun expiredOrConsumedPairingCodeIsRefusedWithoutIssuingCode() {
        val (backend, router) = newRouter()
        val (clientId, _) = register(router)
        backend.pairingExpired = true
        val resp = router.handle(
            req(
                "POST", "/oauth/authorize",
                form(
                    mapOf(
                        "client_id" to clientId, "redirect_uri" to redirect, "response_type" to "code",
                        "scope" to "phone:read", "code_challenge" to challengeFor(verifier),
                        "code_challenge_method" to "S256", "pairing_code" to "424242", "action" to "approve"
                    )
                )
            )
        )
        assertEquals(403, resp.status)
        assertTrue(resp.headers.entries.none { it.key.equals("Location", true) })
        assertTrue(text(resp).contains("pairing_code"))
    }

    // ---------- Phase 3: pairing window, DCR limits, trusted proxy ----------

    private fun closedWindowRouter(): Pair<FakeBackend, HttpRouter> {
        val backend = FakeBackend().apply { windowForcedOpen = false }
        return backend to HttpRouter(backend, { now }, registerLimitPerMinute = 1000)
    }

    private fun authorizePostBody(clientId: String, pairing: String): String = consentPost(clientId, pairing)

    // ---------- pairing code transport and normalization ----------

    private fun consentPost(clientId: String, pairing: String): String = form(
        mapOf(
            "client_id" to clientId, "redirect_uri" to redirect, "response_type" to "code",
            "scope" to "phone:read", "code_challenge" to challengeFor(verifier),
            "code_challenge_method" to "S256", "pairing_code" to pairing, "action" to "approve"
        )
    )

    @Test fun closedPairingWindowRefusesRegistrationAndConsent() {
        val (_, router) = closedWindowRouter()
        val reg = router.handle(req("POST", "/oauth/register", regBody))
        assertEquals(403, reg.status)
        assertEquals("pairing_closed", json(reg).getString("error"))
        assertEquals(403, router.handle(req("GET", authorizeQuery("anything"))).status)
        assertEquals(403, router.handle(req("POST", "/oauth/authorize", authorizePostBody("anything", "424242"))).status)
    }

    @Test fun pairingClosedIsLoggedOncePerMinuteNotPerRequest() {
        val (backend, router) = closedWindowRouter()
        repeat(3) { router.handle(req("POST", "/oauth/register", regBody)) }
        router.handle(req("GET", authorizeQuery("anything")))
        val closed = backend.logs.filter { it.third == "error:pairing_closed" }
        assertEquals(1, closed.size)
        now += 60_000
        router.handle(req("POST", "/oauth/register", regBody))
        assertEquals(2, backend.logs.count { it.third == "error:pairing_closed" })
    }

    @Test fun pairedClientsKeepWorkingWhileTheWindowIsClosed() {
        val backend = FakeBackend()
        val router = HttpRouter(backend, { now }, registerLimitPerMinute = 1000)
        val (clientId, secret) = register(router)
        val (access, refresh) = tokenPair(router, clientId, secret)

        backend.windowForcedOpen = false // the window is now closed
        assertEquals(200, mcpCall(router, access, """{"jsonrpc":"2.0","id":1,"method":"ping"}""").status)
        val refreshed = router.handle(
            req("POST", "/oauth/token", form(mapOf("grant_type" to "refresh_token", "refresh_token" to refresh, "client_id" to clientId, "client_secret" to secret)))
        )
        assertEquals(200, refreshed.status)
        assertEquals(200, router.handle(req("GET", "/.well-known/oauth-authorization-server")).status)
        assertEquals(200, router.handle(req("GET", "/.well-known/oauth-protected-resource")).status)
        val revoked = router.handle(
            req("POST", "/oauth/revoke", form(mapOf("token" to access, "client_id" to clientId, "client_secret" to secret)))
        )
        assertEquals(200, revoked.status)
        // and registering a new client is still refused
        assertEquals(403, router.handle(req("POST", "/oauth/register", regBody)).status)
    }

    @Test fun openingTheWindowAllowsPairingAndItClosesAfterTokensAreIssued() {
        val backend = FakeBackend().apply { windowForcedOpen = false }
        val router = HttpRouter(backend, { now }, registerLimitPerMinute = 1000)
        backend.window.open(now)
        val (clientId, secret) = register(router)
        val ok = router.handle(req("POST", "/oauth/authorize", authorizePostBody(clientId, "424242")))
        assertEquals(302, ok.status)
        // Consent alone no longer closes the window: the client still has to exchange the code,
        // and if that fails it must be able to retry instead of hitting pairing_closed.
        assertEquals(201, router.handle(req("POST", "/oauth/register", regBody)).status)
        val location = ok.headers.entries.first { it.key.equals("Location", true) }.value
        val code = HttpCore.parseParameters(location.substringAfter('?', "")).getValue("code")
        val token = router.handle(
            req(
                "POST", "/oauth/token",
                form(
                    mapOf(
                        "grant_type" to "authorization_code", "code" to code,
                        "redirect_uri" to redirect, "code_verifier" to verifier,
                        "client_id" to clientId, "client_secret" to secret
                    )
                )
            )
        )
        assertEquals(200, token.status)
        // Tokens issued: pairing complete, window closed, code burned.
        assertEquals(403, router.handle(req("POST", "/oauth/register", regBody)).status)
        assertEquals(403, router.handle(req("GET", authorizeQuery(clientId))).status)
        assertTrue(backend.pairingExpired)
    }

    @Test fun failedTokenExchangeLeavesWindowAndCodeAliveForRetry() {
        val backend = FakeBackend().apply { windowForcedOpen = false }
        val router = HttpRouter(backend, { now }, registerLimitPerMinute = 1000)
        backend.window.open(now)
        val (clientId, secret) = register(router)

        fun exchange(code: String, presentedSecret: String): HttpResponse = router.handle(
            req(
                "POST", "/oauth/token",
                form(
                    mapOf(
                        "grant_type" to "authorization_code", "code" to code,
                        "redirect_uri" to redirect, "code_verifier" to verifier,
                        "client_id" to clientId, "client_secret" to presentedSecret
                    )
                )
            )
        )

        // First attempt: consent approved, then the exchange fails (wrong secret, as when a
        // public-only client never presents the secret it was issued).
        val first = router.handle(req("POST", "/oauth/authorize", authorizePostBody(clientId, "424242")))
        assertEquals(302, first.status)
        val firstCode = HttpCore.parseParameters(
            first.headers.entries.first { it.key.equals("Location", true) }.value.substringAfter('?', "")
        ).getValue("code")
        assertEquals(401, exchange(firstCode, "wrong-secret").status)

        // The window and pairing code survived, so the same client can retry the whole
        // consent + exchange inside the same window without a new code.
        assertFalse(backend.pairingExpired)
        val second = router.handle(req("POST", "/oauth/authorize", authorizePostBody(clientId, "424242")))
        assertEquals(302, second.status)
        val secondCode = HttpCore.parseParameters(
            second.headers.entries.first { it.key.equals("Location", true) }.value.substringAfter('?', "")
        ).getValue("code")
        assertEquals(200, exchange(secondCode, secret).status)

        // Only now is the pairing complete: window closed and code burned.
        assertTrue(backend.pairingExpired)
        assertEquals(403, router.handle(req("POST", "/oauth/register", regBody)).status)
    }

    @Test fun publicClientRegistrationOmitsSecretAndPairsWithoutOne() {
        val (backend, router) = newRouter()
        val body = JSONObject()
            .put("client_name", "GrokLike")
            .put("redirect_uris", org.json.JSONArray().put(redirect))
            .put("scope", "phone:read")
            .put("token_endpoint_auth_method", "none")
            .toString()
        val resp = router.handle(req("POST", "/oauth/register", body))
        assertEquals(201, resp.status)
        val obj = json(resp)
        assertEquals("none", obj.getString("token_endpoint_auth_method"))
        assertFalse("a public client must not be issued a secret", obj.has("client_secret"))
        assertFalse("a public client must not have client_secret_expires_at", obj.has("client_secret_expires_at"))
        assertEquals(now / 1000L, obj.getLong("client_id_issued_at"))
        val clientId = obj.getString("client_id")
        assertTrue(backend.listClients().single().isPublic)

        // Consent + exchange with no secret anywhere; refresh rotation likewise.
        val (access, refresh) = tokenPair(router, clientId, null)
        assertEquals(200, mcpCall(router, access, """{"jsonrpc":"2.0","id":1,"method":"ping"}""").status)
        val refreshed = router.handle(
            req(
                "POST", "/oauth/token",
                form(mapOf("grant_type" to "refresh_token", "refresh_token" to refresh, "client_id" to clientId))
            )
        )
        assertEquals(200, refreshed.status)
        assertEquals(600L, json(refreshed).getLong("expires_in"))
    }

    @Test fun unsupportedAuthMethodRegistrationIsRefused() {
        val (_, router) = newRouter()
        val body = JSONObject()
            .put("client_name", "JwtClient")
            .put("redirect_uris", org.json.JSONArray().put(redirect))
            .put("token_endpoint_auth_method", "private_key_jwt")
            .toString()
        val resp = router.handle(req("POST", "/oauth/register", body))
        assertEquals(400, resp.status)
        assertEquals("invalid_client_metadata", json(resp).getString("error"))
    }

    @Test fun oauthOutcomesAreLoggedWithoutSecrets() {
        val (backend, router) = newRouter()
        val (clientId, secret) = register(router, name = "LoggedClient")
        val code = authorizeCode(router, clientId)
        // Failed exchange first (wrong secret), then a fresh consent + successful exchange.
        val failed = router.handle(
            req(
                "POST", "/oauth/token",
                form(
                    mapOf(
                        "grant_type" to "authorization_code", "code" to code,
                        "redirect_uri" to redirect, "code_verifier" to verifier,
                        "client_id" to clientId, "client_secret" to "wrong-secret"
                    )
                )
            )
        )
        assertEquals(401, failed.status)
        // Same claimed session: re-consent and exchange succeed without a new code.
        tokenPair(router, clientId, secret)

        val events = backend.logs.map { it.first to it.third }
        assertTrue(events.contains("oauth_register" to "ok:client_secret_post"))
        assertTrue(events.contains("oauth_authorize" to "ok"))
        assertTrue(events.contains("oauth_token" to "error:invalid_client"))
        assertTrue(events.contains("oauth_token" to "ok:authorization_code"))
        // Client names are logged; secrets, codes and the pairing code never are.
        assertTrue(backend.logs.any { it.second == "LoggedClient" })
        val all = backend.logs.joinToString(" ") { "${it.first} ${it.second} ${it.third}" }
        assertFalse(all.contains(secret))
        assertFalse(all.contains(code))
        assertFalse(all.contains("424242"))
        assertFalse(all.contains(verifier))
    }

    @Test fun repeatedOAuthFailuresCannotFloodTheLog() {
        val (backend, router) = newRouter()
        repeat(25) { router.handle(req("POST", "/oauth/token", form(mapOf("grant_type" to "bogus")))) }
        assertEquals(10, backend.logs.count { it.third == "error:unsupported_grant_type" })
    }

    @Test fun registrationTreatsExplicitJsonNullFieldsAsAbsent() {
        val (_, router) = newRouter()
        val body = JSONObject()
            .put("client_name", JSONObject.NULL)
            .put("redirect_uris", org.json.JSONArray().put(redirect))
            .put("scope", JSONObject.NULL)
            .put("token_endpoint_auth_method", JSONObject.NULL)
            .toString()
        val resp = router.handle(req("POST", "/oauth/register", body))
        assertEquals(201, resp.status)
        val obj = json(resp)
        assertEquals("MCP client", obj.getString("client_name"))
        // Explicit JSON null counts as absent: public by default, no secret issued.
        assertEquals("none", obj.getString("token_endpoint_auth_method"))
        assertFalse(obj.has("client_secret"))
        assertFalse(obj.has("client_secret_expires_at"))
    }

    @Test fun pairingClosedLogsOnFirstHitEvenAtZeroClock() {
        now = 0L
        val (backend, router) = closedWindowRouter()
        router.handle(req("POST", "/oauth/register", regBody))
        assertEquals(1, backend.logs.count { it.third == "error:pairing_closed" })
    }

    @Test fun theWindowClosesByItselfAfterTenMinutes() {
        val backend = FakeBackend().apply { windowForcedOpen = false }
        val router = HttpRouter(backend, { now }, registerLimitPerMinute = 1000)
        backend.window.open(now)
        assertEquals(201, router.handle(req("POST", "/oauth/register", regBody)).status)
        now += PairingWindowController.DURATION_MS - 1
        assertEquals(201, router.handle(req("POST", "/oauth/register", regBody)).status)
        now += 1
        assertEquals(403, router.handle(req("POST", "/oauth/register", regBody)).status)
    }

    @Test fun revokeAllClosesTheWindow() {
        val backend = FakeBackend().apply { windowForcedOpen = false }
        val router = HttpRouter(backend, { now }, registerLimitPerMinute = 1000)
        backend.window.open(now)
        assertEquals(201, router.handle(req("POST", "/oauth/register", regBody)).status)
        backend.revokeAll()
        assertEquals(403, router.handle(req("POST", "/oauth/register", regBody)).status)
    }

    @Test fun registrationIsRateLimitedToFivePerMinute() {
        val router = HttpRouter(FakeBackend(), { now }) // default limit
        repeat(5) { assertEquals(201, router.handle(req("POST", "/oauth/register", regBody)).status) }
        val sixth = router.handle(req("POST", "/oauth/register", regBody))
        assertEquals(429, sixth.status)
        assertTrue(sixth.headers.keys.any { it.equals("Retry-After", true) })
        now += 60_000
        assertEquals(201, router.handle(req("POST", "/oauth/register", regBody)).status)
    }

    // --- trusted reverse proxy (tsnet helper) ---

    private val proxySecret = "s3cr3t-s3cr3t-s3cr3t-s3cr3t-s3cr3t-0123"
    private val fqdn = "phone.tail1234.ts.net"

    private fun proxyRouter(ready: Boolean = true): Pair<FakeBackend, HttpRouter> {
        val backend = FakeBackend()
        return backend to HttpRouter(
            backend, { now }, proxySecret = { proxySecret },
            trustedHost = { if (ready) fqdn else null }, registerLimitPerMinute = 1000
        )
    }

    private fun viaProxy(
        method: String, target: String, body: String = "", extra: Map<String, String> = emptyMap(),
        secret: String? = proxySecret, host: String? = fqdn, proto: String? = "https"
    ): HttpRequest {
        val h = LinkedHashMap<String, String>()
        if (secret != null) h["X-Nabd-Proxy-Auth"] = secret
        if (host != null) h["X-Forwarded-Host"] = host
        if (proto != null) h["X-Forwarded-Proto"] = proto
        h["Host"] = "127.0.0.1:8765"
        h.putAll(extra)
        return req(method, target, body, h)
    }

    @Test fun forwardedHeadersWithoutTheSecretAreRefused() {
        val (_, router) = proxyRouter()
        for (secret in listOf<String?>(null, "", "wrong", proxySecret + "x", proxySecret.dropLast(1))) {
            val r = router.handle(viaProxy("GET", "/.well-known/oauth-protected-resource", secret = secret))
            assertEquals("secret=$secret", 403, r.status)
        }
        // A local app that only sets X-Forwarded-* (no secret at all) is refused too.
        val spoof = router.handle(
            req("GET", "/.well-known/oauth-protected-resource", headers = mapOf("X-Forwarded-Host" to fqdn, "X-Forwarded-Proto" to "https"))
        )
        assertEquals(403, spoof.status)
        for (name in listOf("Forwarded", "X-Real-IP", "X-Forwarded-For")) {
            assertEquals(name, 403, router.handle(req("GET", "/.well-known/oauth-protected-resource", headers = mapOf(name to "x"))).status)
        }
    }

    @Test fun trustedProxyNeedsAReadyTunnelAndMatchingForwardedValues() {
        val (_, notReady) = proxyRouter(ready = false)
        assertEquals(403, notReady.handle(viaProxy("GET", "/.well-known/oauth-protected-resource")).status)
        val (_, router) = proxyRouter()
        assertEquals(403, router.handle(viaProxy("GET", "/.well-known/oauth-protected-resource", host = "evil.example")).status)
        assertEquals(403, router.handle(viaProxy("GET", "/.well-known/oauth-protected-resource", host = null)).status)
        assertEquals(403, router.handle(viaProxy("GET", "/.well-known/oauth-protected-resource", proto = "http")).status)
        assertEquals(403, router.handle(viaProxy("GET", "/.well-known/oauth-protected-resource", proto = null)).status)
        assertEquals(200, router.handle(viaProxy("GET", "/.well-known/oauth-protected-resource")).status)
    }

    @Test fun forwardedHeadersAreRefusedImmediatelyWhenTunnelLeavesReadyState() {
        val backend = FakeBackend()
        val machine = TunnelStateMachine(NetMode.FUNNEL)
        var secret: String? = proxySecret
        val router = HttpRouter(
            backend,
            { now },
            proxySecret = { secret },
            trustedHost = { (machine.state as? TunnelState.Ready)?.fqdn },
            registerLimitPerMinute = 1000
        )
        machine.onLine("""{"event":"ready","fqdn":"$fqdn","mode":"funnel"}""")
        assertEquals(200, router.handle(viaProxy("GET", "/.well-known/oauth-protected-resource")).status)

        // Process exits or stops -> state transitions away from READY and secret is cleared.
        machine.onProcessExit()
        secret = null
        assertEquals(403, router.handle(viaProxy("GET", "/.well-known/oauth-protected-resource")).status)
    }

    @Test fun metadataUsesThePublicHttpsNameOnlyForTheTrustedProxy() {
        val (_, router) = proxyRouter()
        val base = "https://$fqdn"
        val disc = json(router.handle(viaProxy("GET", "/.well-known/oauth-authorization-server")))
        assertEquals(base, disc.getString("issuer"))
        assertEquals("$base/oauth/authorize", disc.getString("authorization_endpoint"))
        assertEquals("$base/oauth/token", disc.getString("token_endpoint"))
        assertEquals("$base/oauth/register", disc.getString("registration_endpoint"))
        assertEquals("$base/oauth/revoke", disc.getString("revocation_endpoint"))
        val pr = json(router.handle(viaProxy("GET", "/.well-known/oauth-protected-resource")))
        assertEquals("$base/mcp", pr.getString("resource"))
        assertEquals(base, pr.getJSONArray("authorization_servers").getString(0))
        // Plain local requests keep the loopback names.
        val local = json(router.handle(req("GET", "/.well-known/oauth-authorization-server")))
        assertEquals("http://127.0.0.1:8765", local.getString("issuer"))
    }

    @Test fun unauthorizedMcpAdvertisesResourceMetadata() {
        val (_, router) = proxyRouter()
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""
        val external = router.handle(viaProxy("POST", "/mcp", body))
        assertEquals(401, external.status)
        val ext = external.headers.entries.first { it.key.equals("WWW-Authenticate", true) }.value
        assertTrue(ext, ext.startsWith("Bearer "))
        assertTrue(ext, ext.contains("resource_metadata=\"https://$fqdn/.well-known/oauth-protected-resource\""))
        assertFalse("no credentials: no error attribute", ext.contains("error="))

        val local = router.handle(req("POST", "/mcp", body))
        val loc = local.headers.entries.first { it.key.equals("WWW-Authenticate", true) }.value
        assertTrue(loc, loc.contains("resource_metadata=\"http://127.0.0.1:8765/.well-known/oauth-protected-resource\""))

        val bad = router.handle(req("POST", "/mcp", body, mapOf("Authorization" to "Bearer nope")))
        val badHeader = bad.headers.entries.first { it.key.equals("WWW-Authenticate", true) }.value
        assertTrue(badHeader, badHeader.contains("error=\"invalid_token\""))
        assertTrue(badHeader, badHeader.contains("resource_metadata="))
    }

    @Test fun consentSubmitAcceptsOwnAndOpaqueOriginsBehindTheProxy() {
        val (_, router) = proxyRouter()
        val (clientId, _) = register(router)
        // Consent page served over Funnel, submitted from the same origin: accepted.
        assertEquals(302, router.handle(viaProxy("POST", "/oauth/authorize", authorizePostBody(clientId, "424242"), mapOf("Origin" to "https://$fqdn"))).status)
        // Opaque webview origin and loopback origin are accepted too (pairing code still required).
        val (_, r2) = proxyRouter()
        val (c2, _) = register(r2)
        assertEquals(302, r2.handle(viaProxy("POST", "/oauth/authorize", authorizePostBody(c2, "424242"), mapOf("Origin" to "null"))).status)
        // A real foreign origin form post is still refused.
        assertEquals(403, router.handle(viaProxy("POST", "/oauth/authorize", "client_id=$clientId", mapOf("Origin" to "https://evil.example"))).status)
    }

    @Test fun fullOAuthFlowWorksThroughTheTrustedProxy() {
        val (_, router) = proxyRouter()
        val confBody = JSONObject(regBody).put("token_endpoint_auth_method", "client_secret_post").toString()
        val regResp = router.handle(viaProxy("POST", "/oauth/register", confBody))
        assertEquals(201, regResp.status)
        val clientId = json(regResp).getString("client_id")
        val secret = json(regResp).getString("client_secret")
        val code = router.handle(viaProxy("POST", "/oauth/authorize", authorizePostBody(clientId, "424242"), mapOf("Origin" to "https://$fqdn")))
        assertEquals(302, code.status)
        val loc = code.headers.entries.first { it.key.equals("Location", true) }.value
        val authCode = HttpCore.parseParameters(loc.substringAfter('?', "")).getValue("code")
        val tok = router.handle(
            viaProxy(
                "POST", "/oauth/token",
                form(mapOf("grant_type" to "authorization_code", "code" to authCode, "redirect_uri" to redirect, "code_verifier" to verifier, "client_id" to clientId, "client_secret" to secret))
            )
        )
        assertEquals(200, tok.status)
        val access = json(tok).getString("access_token")
        val ping = router.handle(viaProxy("POST", "/mcp", """{"jsonrpc":"2.0","id":1,"method":"ping"}""", mapOf("Authorization" to "Bearer $access")))
        assertEquals(200, ping.status)
    }

    @Test fun consentPageAcceptsTheCodeInAnyDigitScriptAndWithPastedMarks() {
        for (typed in listOf("424242", "٤٢٤٢٤٢", "۴۲۴۲۴۲", " ٤٢٤ ٢٤٢ ", "\u200F٤٢٤٢٤٢\u200F", "424242\n")) {
            val (_, router) = newRouter()
            val (clientId, _) = register(router)
            // form() percent-encodes as UTF-8, exactly what a browser submits for this input.
            val resp = router.handle(req("POST", "/oauth/authorize", consentPost(clientId, typed)))
            assertEquals("typed=${typed.map { it.code }}", 302, resp.status)
        }
    }

    @Test fun consentPageStillRejectsAWrongCodeInArabicDigits() {
        val (_, router) = newRouter()
        val (clientId, _) = register(router)
        val resp = router.handle(req("POST", "/oauth/authorize", consentPost(clientId, "٤٢٤٢٤٣")))
        assertEquals(403, resp.status)
        assertTrue(resp.headers.entries.none { it.key.equals("Location", true) })
    }

    @Test fun noReadableCodeGivesAHelpfulPageAndNoRedirect() {
        val (backend, router) = newRouter()
        val (clientId, _) = register(router)
        backend.pairingUnavailable = true
        val resp = router.handle(req("POST", "/oauth/authorize", consentPost(clientId, "424242")))
        assertEquals(403, resp.status)
        assertTrue(resp.headers.entries.none { it.key.equals("Location", true) })
        assertTrue(text(resp).contains("pairing_code")) // the form is shown again
    }
    // Regression: with `form-action 'self'` only, Chromium blocks the 302 to the client's callback
    // (a different port), so tapping "approve" did nothing.

    private fun cspOf(resp: HttpResponse): String =
        resp.headers.entries.first { it.key.equals("Content-Security-Policy", true) }.value

    @Test fun consentPageCspAllowsTheRegisteredRedirectOriginForTheFormRedirect() {
        val (_, router) = newRouter()
        val (clientId, _) = register(router)
        val resp = router.handle(req("GET", authorizeQuery(clientId)))
        assertEquals(200, resp.status)
        assertEquals(
            "default-src 'none'; style-src 'unsafe-inline'; form-action 'self' http://127.0.0.1:9999; frame-ancestors 'none'",
            cspOf(resp)
        )
        assertEquals("DENY", resp.headers["X-Frame-Options"])
    }

    @Test fun theOriginInCspCoversTheLocationOfTheApproveRedirect() {
        val (_, router) = newRouter()
        val (clientId, _) = register(router)
        val page = router.handle(req("GET", authorizeQuery(clientId)))
        val post = router.handle(req("POST", "/oauth/authorize", consentPost(clientId, "424242")))
        assertEquals(302, post.status)
        val location = java.net.URI(post.headers.entries.first { it.key.equals("Location", true) }.value)
        val origin = "${location.scheme}://${location.host}:${location.port}"
        assertTrue(cspOf(page).contains("form-action 'self' $origin;"))
    }

    @Test fun theConsentPageAfterAWrongCodeKeepsTheSameCsp() {
        val (_, router) = newRouter()
        val (clientId, _) = register(router)
        val resp = router.handle(req("POST", "/oauth/authorize", consentPost(clientId, "000000")))
        assertEquals(403, resp.status)
        assertTrue(cspOf(resp).contains("form-action 'self' http://127.0.0.1:9999;"))
    }

    @Test fun theSubmitButtonsAndFormTargetAreWellFormed() {
        val (_, router) = newRouter()
        val (clientId, _) = register(router)
        val html = text(router.handle(req("GET", authorizeQuery(clientId))))
        assertTrue(html.contains("<form method=\"post\" action=\"/oauth/authorize\">"))
        assertTrue(html.contains("<button type=\"submit\" name=\"action\" value=\"approve\""))
        assertTrue(html.contains("name=\"pairing_code\""))
        assertFalse("no script is needed or allowed", html.contains("<script", ignoreCase = true))
    }

    @Test fun errorPagesGetNoExtraFormActionOrigin() {
        val (_, router) = newRouter()
        val err = router.handle(req("GET", authorizeQuery("no-such-client")))
        assertTrue(cspOf(err).contains("form-action 'self';"))
    }


    // ---------- NP-L5: dynamic client registration bounds + unverified-client notice ----------

    private fun registerBody(name: String?, uris: List<String>): String {
        val o = JSONObject().put("redirect_uris", org.json.JSONArray(uris))
        if (name != null) o.put("client_name", name)
        return o.toString()
    }

    @Test fun registerRejectsClientNameLongerThan64With400InvalidClientMetadata() {
        val (_, router) = newRouter()
        val resp = router.handle(req("POST", "/oauth/register", registerBody("a".repeat(65), listOf(redirect))))
        assertEquals(400, resp.status)
        assertEquals("invalid_client_metadata", json(resp).getString("error"))
    }

    @Test fun registerAcceptsClientNameOfExactly64() {
        val (_, router) = newRouter()
        val resp = router.handle(req("POST", "/oauth/register", registerBody("a".repeat(64), listOf(redirect))))
        assertEquals(201, resp.status)
    }

    @Test fun controlCharactersAreStrippedBeforeTheNameLengthIsMeasured() {
        val (_, router) = newRouter()
        val name = "a".repeat(60) + "\n\r\u0000\u2028\u0007" + "bcd"
        val resp = router.handle(req("POST", "/oauth/register", registerBody(name, listOf(redirect))))
        assertEquals(201, resp.status)
        assertEquals("a".repeat(60) + "bcd", json(resp).getString("client_name"))
    }

    @Test fun registerRejectsMoreThanFourRedirectUris() {
        val (_, router) = newRouter()
        val uris = (1..5).map { "http://127.0.0.1:999$it/cb" }
        val resp = router.handle(req("POST", "/oauth/register", registerBody("c", uris)))
        assertEquals(400, resp.status)
        assertEquals("invalid_client_metadata", json(resp).getString("error"))
    }

    @Test fun registerAcceptsExactlyFourRedirectUris() {
        val (_, router) = newRouter()
        val uris = (1..4).map { "http://127.0.0.1:999$it/cb" }
        assertEquals(201, router.handle(req("POST", "/oauth/register", registerBody("c", uris))).status)
    }

    @Test fun theStoreEnforcesTheSameLimitsForEveryBackend() {
        val store = OAuthStore()
        val tooMany = (1..5).map { "http://127.0.0.1:999$it/cb" }
        assertEquals("invalid_client_metadata", (store.registerClient("c", tooMany, "phone:read", 1L) as RegisterOutcome.Failure).error)
        assertEquals("invalid_client_metadata", (store.registerClient("x".repeat(65), listOf(redirect), "phone:read", 1L) as RegisterOutcome.Failure).error)
    }

    @Test fun consentPageMarksTheClientAsUnverified() {
        val (_, router) = newRouter()
        val (clientId, _) = register(router, name = "Totally Legit Bank")
        val html = text(router.handle(req("GET", authorizeQuery(clientId))))
        assertTrue(html.contains("عميل غير موثّق — الاسم مُعلن من العميل نفسه"))
        assertTrue(html.indexOf("Totally Legit Bank") < html.indexOf("عميل غير موثّق"))
    }

    @Test fun theUnverifiedNoticeAlsoAppearsOnTheWrongCodePage() {
        val (_, router) = newRouter()
        val (clientId, _) = register(router)
        val resp = router.handle(req("POST", "/oauth/authorize", consentPost(clientId, "000000")))
        assertEquals(403, resp.status)
        assertTrue(text(resp).contains("عميل غير موثّق — الاسم مُعلن من العميل نفسه"))
    }

    private fun exchange(router: HttpRouter, clientId: String, secret: String, code: String, verifierOverride: String = verifier): HttpResponse =
        router.handle(
            req(
                "POST", "/oauth/token",
                form(
                    mapOf(
                        "grant_type" to "authorization_code",
                        "code" to code,
                        "redirect_uri" to redirect,
                        "code_verifier" to verifierOverride,
                        "client_id" to clientId,
                        "client_secret" to secret
                    )
                )
            )
        )

    private fun approve(router: HttpRouter, clientId: String): HttpResponse =
        router.handle(
            req(
                "POST", "/oauth/authorize",
                form(
                    mapOf(
                        "client_id" to clientId,
                        "redirect_uri" to redirect,
                        "response_type" to "code",
                        "scope" to "phone:read",
                        "state" to "state-1",
                        "code_challenge" to challengeFor(verifier),
                        "code_challenge_method" to "S256",
                        "pairing_code" to "424242",
                        "action" to "approve"
                    )
                )
            )
        )

    @Test fun secondClientCannotApproveWithSamePairingCode() {
        val (backend, router) = newRouter()
        val (aId, aSecret) = register(router, "ClientA")
        val (bId, _) = register(router, "ClientB")
        val codeA = authorizeCode(router, aId)
        // B presents the same correct code while A's session is claimed: refused, no code issued.
        val refused = approve(router, bId)
        assertEquals(403, refused.status)
        assertTrue(text(refused).contains("محجوز"))
        assertTrue(backend.logs.any { it.third == "error:pairing_conflict" })
        // The claim is untouched: A still completes, and afterwards the code is burned for B too.
        assertEquals(200, exchange(router, aId, aSecret, codeA).status)
        assertEquals(403, approve(router, bId).status)
    }

    @Test fun sameClientRetryAfterFailedExchangeStillWorks() {
        val (_, router) = newRouter()
        val (aId, aSecret) = register(router, "ClientA")
        val firstCode = authorizeCode(router, aId)
        // Failed exchange (wrong verifier): the claimed session stays alive for the same client.
        assertEquals(400, exchange(router, aId, aSecret, firstCode, verifierOverride = "x".repeat(43)).status)
        val secondCode = authorizeCode(router, aId)
        assertEquals(200, exchange(router, aId, aSecret, secondCode).status)
    }

    @Test fun newWindowCancelsPreviousAttemptAndStaleCodeCannotExchange() {
        val (backend, router) = newRouter()
        val (aId, aSecret) = register(router, "ClientA")
        val (bId, bSecret) = register(router, "ClientB")
        val codeA = authorizeCode(router, aId) // A claims session 1
        backend.rotatePairingCode(2_000L) // «رمز جديد» cancels session 1, pending codes included
        val codeB = authorizeCode(router, bId) // B claims session 2
        // Policy: A's pending code died with its session; the newer window is unaffected.
        assertEquals(400, exchange(router, aId, aSecret, codeA).status)
        assertFalse(backend.pairingExpired)
        assertEquals(bId, backend.pairingClaim?.clientId)
        // B completes its own session normally.
        assertEquals(200, exchange(router, bId, bSecret, codeB).status)
        assertTrue(backend.pairingExpired)
    }

    @Test fun pendingCodesInvalidatedAfterClaimedIssuance() {
        val (backend, router) = newRouter()
        val (aId, aSecret) = register(router, "ClientA")
        val (bId, bSecret) = register(router, "ClientB")
        val codeB = authorizeCode(router, bId) // B claims session 1, code pending
        backend.rotatePairingCode(2_000L)
        val codeA = authorizeCode(router, aId) // A claims session 2
        assertEquals(200, exchange(router, aId, aSecret, codeA).status)
        // B's pre-obtained code was invalidated by A's completed pairing.
        assertEquals(400, exchange(router, bId, bSecret, codeB).status)
    }

    /** Runs [tasks] on parallel threads released together; returns their results in order. */
    private fun <T> concurrently(tasks: List<() -> T>): List<T> {
        val ready = java.util.concurrent.CountDownLatch(tasks.size)
        val go = java.util.concurrent.CountDownLatch(1)
        val results = arrayOfNulls<Any?>(tasks.size)
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val threads = tasks.mapIndexed { i, task ->
            Thread {
                ready.countDown()
                go.await()
                try { results[i] = task() } catch (t: Throwable) { errors.add(t) }
            }.apply { start() }
        }
        ready.await()
        go.countDown()
        threads.forEach { it.join(30_000) }
        assertTrue("worker errors: $errors", errors.isEmpty())
        @Suppress("UNCHECKED_CAST")
        return results.map { it as T }
    }

    @Test fun concurrentExchangesOfTwoCodesForClaimedClientIssueExactlyOneTokenFamily() {
        val (_, router) = newRouter()
        val (aId, aSecret) = register(router, "ClientA")
        // Same claimed client approves twice (retry path), holding two pending codes.
        val code1 = authorizeCode(router, aId)
        val code2 = authorizeCode(router, aId)
        val statuses = concurrently(listOf(
            { exchange(router, aId, aSecret, code1).status },
            { exchange(router, aId, aSecret, code2).status }
        ))
        // Exchange + completion are atomic: exactly one succeeds, the other code is invalidated.
        assertEquals(listOf(200, 400), statuses.sorted())
    }

    @Test fun concurrentStaleExchangeLosesToNewerSessionCompletion() {
        val (backend, router) = newRouter()
        val (aId, aSecret) = register(router, "ClientA")
        val (bId, bSecret) = register(router, "ClientB")
        val codeA = authorizeCode(router, aId) // session 1
        backend.rotatePairingCode(2_000L) // cancels session 1
        val codeB = authorizeCode(router, bId) // session 2, claimed by B
        val statuses = concurrently(listOf(
            { exchange(router, aId, aSecret, codeA).status },
            { exchange(router, bId, bSecret, codeB).status }
        ))
        assertEquals(400, statuses[0]) // stale code rejected
        assertEquals(200, statuses[1]) // newer session completes
        assertTrue(backend.pairingExpired)
    }

    @Test fun claimStorageFailureRefusesApprovalFailClosed() {
        val (backend, router) = newRouter()
        val (aId, _) = register(router, "ClientA")
        val (bId, _) = register(router, "ClientB")
        backend.pairingStore.failWrites = true // commit() fails
        val refused = approve(router, aId)
        assertEquals(503, refused.status)
        assertTrue(backend.logs.any { it.third == "error:pairing_storage_failed" })
        assertNull(backend.pairingClaim) // nothing half-claimed
        // Storage recovers: A can claim, and B is then refused as a second client.
        backend.pairingStore.failWrites = false
        assertEquals(302, approve(router, aId).status)
        assertEquals(403, approve(router, bId).status)
    }

    @Test fun openingNewWindowWhileApprovalPendingInvalidatesPendingCodes() {
        val (backend, router) = newRouter()
        val (aId, aSecret) = register(router, "ClientA")
        val codeA = authorizeCode(router, aId)
        backend.rotatePairingCode(2_000L)
        assertEquals(400, exchange(router, aId, aSecret, codeA).status)
        assertNull(backend.pairingClaim)
    }

    @Test fun clientNameCannotInjectFakeLogLines() {
        val (backend, router) = newRouter()
        register(router, "Evil\n2026-01-01 fake oauth_token ok\r\nsecond line")
        assertTrue(backend.logs.isNotEmpty())
        for ((tool, client, result) in backend.logs) {
            assertFalse(tool.contains('\n')); assertFalse(client.contains('\n')); assertFalse(result.contains('\n'))
            assertFalse(client.contains('\r'))
        }
        val stored = backend.listClients().single().name
        assertFalse(stored.contains('\n'))
        assertFalse(stored.contains('\r'))
    }

    // ---- PR #58 security-review fixes: stale-approval race + auth-method enforcement ----

    @Test fun pauseBetweenApprovalAndExchangeMintsNoToken() {
        val (backend, router) = newRouter()
        val (aId, aSecret) = register(router, "ClientA")
        val codeA = authorizeCode(router, aId)
        backend.gate.cancelSession(invalidatePending = true, burn = false) // Pause
        assertEquals(400, exchange(router, aId, aSecret, codeA).status)
        assertNull(backend.pairingClaim)
    }

    @Test fun revokeAllBetweenApprovalAndExchangeMintsNoToken() {
        val (backend, router) = newRouter()
        val (aId, aSecret) = register(router, "ClientA")
        val codeA = authorizeCode(router, aId)
        backend.revokeAll()
        assertEquals(400, exchange(router, aId, aSecret, codeA).status)
    }

    @Test fun codeCreatedAfterSessionCancelledCannotExchange() {
        // The exact P1 interleaving: approval check passed, «رمز جديد» cancelled the session,
        // and only then was the code created (bound to the dead session). Exchange must refuse.
        val (backend, router) = newRouter()
        val (aId, aSecret) = register(router, "ClientA")
        assertEquals(302, approve(router, aId).status) // claims the live session
        val deadSession = backend.gate.currentState()!!.sessionId
        backend.rotatePairingCode(2_000L) // new window cancels the old session
        val stale = backend.store.createAuthorizationCode(
            aId, redirect, "phone:read", challengeFor(verifier), now, deadSession
        ) as CreateCodeOutcome.Success
        assertEquals(400, exchange(router, aId, aSecret, stale.code).status)
    }

    @Test fun concurrentExchangeOfTwoCodesSucceedsOnce() {
        val (backend, router) = newRouter()
        val (aId, aSecret) = register(router, "ClientA")
        val code1 = authorizeCode(router, aId)
        val code2 = authorizeCode(router, aId)
        val ready = java.util.concurrent.CountDownLatch(2)
        val go = java.util.concurrent.CountDownLatch(1)
        val statuses = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val threads = listOf(code1, code2).map { code ->
            Thread {
                ready.countDown(); go.await()
                statuses.add(exchange(router, aId, aSecret, code).status)
            }.apply { start() }
        }
        ready.await(); go.countDown()
        threads.forEach { it.join(30_000) }
        assertEquals(listOf(200, 400), statuses.sorted())
        assertNull(backend.pairingClaim) // session completed exactly once
    }

    private fun registerWithMethod(router: HttpRouter, method: String): Pair<String, String?> {
        val body = JSONObject()
            .put("client_name", "MethodClient")
            .put("redirect_uris", org.json.JSONArray().put(redirect))
            .put("scope", "phone:read")
            .put("token_endpoint_auth_method", method)
            .toString()
        val resp = router.handle(req("POST", "/oauth/register", body))
        assertEquals(201, resp.status)
        val obj = json(resp)
        return obj.getString("client_id") to obj.optString("client_secret").takeIf { it.isNotEmpty() }
    }

    private fun basicHeader(clientId: String, secret: String): String =
        "Basic " + Base64.getEncoder().encodeToString("$clientId:$secret".toByteArray(Charsets.UTF_8))

    @Test fun basicClientCannotAuthenticateViaFormPost() {
        val (_, router) = newRouter()
        val (clientId, secret) = registerWithMethod(router, "client_secret_basic")
        val code = authorizeCode(router, clientId)
        assertEquals(401, exchange(router, clientId, secret!!, code).status) // form post: refused
        val code2 = authorizeCode(router, clientId)
        val viaBasic = router.handle(
            req(
                "POST", "/oauth/token",
                form(
                    mapOf(
                        "grant_type" to "authorization_code", "code" to code2,
                        "redirect_uri" to redirect, "code_verifier" to verifier
                    )
                ),
                mapOf("Authorization" to basicHeader(clientId, secret))
            )
        )
        assertEquals(200, viaBasic.status)
    }

    @Test fun publicClientCannotAuthenticateViaBasic() {
        val (_, router) = newRouter()
        val (clientId, _) = registerWithMethod(router, "none")
        val code = authorizeCode(router, clientId)
        val viaBasic = router.handle(
            req(
                "POST", "/oauth/token",
                form(
                    mapOf(
                        "grant_type" to "authorization_code", "code" to code,
                        "redirect_uri" to redirect, "code_verifier" to verifier
                    )
                ),
                mapOf("Authorization" to basicHeader(clientId, ""))
            )
        )
        assertEquals(401, viaBasic.status)
        val code2 = authorizeCode(router, clientId)
        val bare = router.handle(
            req(
                "POST", "/oauth/token",
                form(
                    mapOf(
                        "grant_type" to "authorization_code", "code" to code2,
                        "redirect_uri" to redirect, "code_verifier" to verifier,
                        "client_id" to clientId
                    )
                )
            )
        )
        assertEquals(200, bare.status)
    }

    @Test fun trailingSlashAliasesReachCanonicalHandlers() {
        val (_, router) = newRouter()
        val discovery = router.handle(req("GET", "/.well-known/oauth-authorization-server/"))
        assertEquals(200, discovery.status)
        // Advertised endpoints stay canonical, never the alias spelling.
        assertEquals("http://127.0.0.1:8765/oauth/token", json(discovery).getString("token_endpoint"))
        assertEquals(200, router.handle(req("GET", "/.well-known/oauth-protected-resource/")).status)
        // Token handler, not 404: empty grant is its own 400.
        val token = router.handle(req("POST", "/oauth/token/", ""))
        assertEquals(400, token.status)
        assertTrue(text(token).contains("grant_type is required"))
        // MCP handler, not 404: unauthenticated is its 401.
        val mcp = router.handle(
            req("POST", "/mcp/", "{}", mapOf("Content-Type" to "application/json"))
        )
        assertEquals(401, mcp.status)
        // Register handler with its JSON content type enforced on the alias too.
        val regBody = JSONObject()
            .put("client_name", "AliasClient")
            .put("redirect_uris", org.json.JSONArray().put(redirect))
            .put("scope", "phone:read")
            .toString()
        val reg = router.handle(
            req("POST", "/oauth/register/", regBody, mapOf("Content-Type" to "application/json"))
        )
        assertEquals(201, reg.status)
    }

    @Test fun discoveryWithResourcePathAppendedIsServed() {
        val (_, router) = newRouter()
        val prm = router.handle(req("GET", "/.well-known/oauth-protected-resource/mcp"))
        assertEquals(200, prm.status)
        assertEquals("http://127.0.0.1:8765/mcp", json(prm).getString("resource"))
        val asm = router.handle(req("GET", "/.well-known/oauth-authorization-server/mcp"))
        assertEquals(200, asm.status)
        assertEquals("http://127.0.0.1:8765/oauth/token", json(asm).getString("token_endpoint"))
    }

    @Test fun resourcePrefixedOAuthPathsReachCanonicalHandlers() {
        val (_, router) = newRouter()
        val token = router.handle(req("POST", "/mcp/oauth/token", ""))
        assertEquals(400, token.status)
        assertTrue(text(token).contains("grant_type is required"))
        assertEquals(200, router.handle(req("GET", "/mcp/.well-known/oauth-protected-resource")).status)
    }

    @Test fun unknownPathsStill404AfterNormalization() {
        val (_, router) = newRouter()
        for (path in listOf("/oauth/nope", "/foo/", "/mcp/oauth/nope", "/oauth/token/extra", "/")) {
            assertEquals(path, 404, router.handle(req("GET", path)).status)
        }
    }

    @Test fun aliasesKeepOriginGuards() {
        val (_, router) = newRouter()
        val foreign = mapOf("Origin" to "http://evil.example")
        assertEquals(403, router.handle(req("POST", "/oauth/token/", "grant_type=x", foreign)).status)
        assertEquals(403, router.handle(req("POST", "/mcp/oauth/token", "grant_type=x", foreign)).status)
        assertEquals(403, router.handle(req("POST", "/oauth/authorize/", "x=1", foreign)).status)
        // Consent navigation stays open on the alias spelling too.
        val (clientId, _) = register(router)
        val page = router.handle(
            req("GET", authorizeQuery(clientId).replace("/oauth/authorize?", "/oauth/authorize/?"), headers = foreign)
        )
        assertEquals(200, page.status)
    }
}
