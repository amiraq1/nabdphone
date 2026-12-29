package com.amnabd.nabdphone

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class AppChannelServerTest {

    private val secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    private val now = 1_700_000_000_000L

    private open class FakeChannelBackend : BridgeBackend {
        var pairingOpen = true
        var paused = false
        var sensitiveRefusal = false
        val logs = mutableListOf<String>()

        override fun registerClient(name: String?, redirectUris: List<String>, scope: String?, nowMs: Long, tokenEndpointAuthMethod: String?) =
            RegisterOutcome.Failure("unused", "unused")
        override fun createAuthorizationCode(clientId: String, redirectUri: String, scope: String, codeChallenge: String, nowMs: Long, pairingSessionId: String?) =
            CreateCodeOutcome.Failure("unused", "unused")
        override fun exchangeAuthorizationCode(code: String, clientId: String?, redirectUri: String?, codeVerifier: String?, clientSecret: String?, nowMs: Long, clientAuthMethod: String?) =
            TokenOutcome.Failure("unused", "unused")
        override fun rotateRefreshToken(refreshToken: String, clientId: String?, clientSecret: String?, nowMs: Long, clientAuthMethod: String?) =
            TokenOutcome.Failure("unused", "unused")
        override fun validateAccessToken(token: String, nowMs: Long) = AccessOutcome.Invalid("unused")
        override fun revokeToken(token: String, clientId: String?, clientSecret: String?, clientAuthMethod: String?) = false
        override fun revokeAll() {}
        override fun listClients(): List<ClientRecord> = emptyList()
        override fun clientCount(): Int = 0
        override fun checkPairingCode(code: String, clientId: String, nowMs: Long) =
            if (code == "424242") PairingCheck.Ok else PairingCheck.Invalid
        override fun isPairingWindowOpen(nowMs: Long) = pairingOpen && !paused
        override fun isPaused() = paused
        override fun callTool(name: String, arguments: JSONObject?): ToolOutcome =
            callTool(name, arguments, CallContext("c1", setOf(Scope.READ)))
        open override fun callTool(name: String, arguments: JSONObject?, call: CallContext): ToolOutcome {
            if (paused && name != "phone_status") {
                return ToolOutcome(true, ToolsDispatcher.refusalText("paused"), "refused:paused")
            }
            if (sensitiveRefusal) {
                return ToolOutcome(true, ToolsDispatcher.refusalText("sensitive_app_blocked"), "refused:sensitive_app_blocked")
            }
            return ToolOutcome(false, """{"ok":true,"tool":"$name"}""", "ok")
        }
        override fun logOperation(tool: String, clientId: String, result: String) {
            logs.add("$tool:$clientId:$result")
        }
    }

    private fun signedReq(method: String, path: String, body: String = "", ts: Long = now): HttpRequest {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val sig = AppChannelServer.signRequest(secret, method, path, ts.toString(), bytes)
        return HttpRequest(
            method = method,
            target = path,
            headers = mapOf(
                AppChannelServer.HEADER_TS to ts.toString(),
                AppChannelServer.HEADER_SIG to sig
            ),
            body = bytes
        )
    }

    @Test
    fun unsignedOrStaleRequestsAreRefused() {
        val backend = FakeChannelBackend()
        val server = AppChannelServer(
            secret, backend,
            approveSession = { _, _, _ -> PairingCheck.Invalid to null },
            completeSession = { _, _ -> false },
            controlEnabled = { false },
            allowControlInFunnel = { false },
            freeControl = { false },
            revokedEpoch = { 0L },
            clock = { now }
        )
        val unsigned = HttpRequest("GET", "/channel/state", emptyMap(), ByteArray(0))
        assertEquals(403, server.handleRequest(unsigned).status)

        val stale = signedReq("GET", "/channel/state", ts = now - 120_000L)
        assertEquals(403, server.handleRequest(stale).status)
    }

    @Test
    fun statePairingAndControlStateFlowThroughSignedChannel() {
        val backend = FakeChannelBackend()
        var completed = false
        val server = AppChannelServer(
            secret, backend,
            approveSession = { code, _, _ ->
                if (code == "424242") PairingCheck.Ok to "sess-1" else PairingCheck.Invalid to null
            },
            completeSession = { clientId, sessionId ->
                completed = (clientId == "c1" && sessionId == "sess-1")
                completed
            },
            controlEnabled = { true },
            allowControlInFunnel = { false },
            freeControl = { true },
            revokedEpoch = { 3L },
            clock = { now }
        )

        val stResp = server.handleRequest(signedReq("GET", "/channel/state"))
        assertEquals(200, stResp.status)
        val stJson = JSONObject(String(stResp.body, Charsets.UTF_8))
        assertTrue(stJson.getBoolean("pairing_window_open"))
        assertTrue(stJson.getBoolean("control_enabled"))
        assertTrue(stJson.getBoolean("free_control"))
        assertEquals(3L, stJson.getLong("revoked_epoch"))

        // Verify response signature
        val respTs = stResp.headers.getValue(AppChannelServer.HEADER_TS)
        val expectedRespSig = AppChannelServer.signResponse(secret, 200, respTs, stResp.body)
        assertEquals(expectedRespSig, stResp.headers.getValue(AppChannelServer.HEADER_SIG))

        val appResp = server.handleRequest(signedReq("POST", "/channel/pairing/approve", """{"pairing_code":"424242","client_id":"c1","revoked_epoch":3}"""))
        val appJson = JSONObject(String(appResp.body, Charsets.UTF_8))
        assertTrue(appJson.getBoolean("ok"))
        assertEquals("sess-1", appJson.getString("session_id"))

        val compResp = server.handleRequest(signedReq("POST", "/channel/pairing/complete", """{"client_id":"c1","session_id":"sess-1","revoked_epoch":3}"""))
        assertTrue(JSONObject(String(compResp.body, Charsets.UTF_8)).getBoolean("ok"))
        assertTrue(completed)
    }

    @Test
    fun toolCallEnforcesScopeGuardAndPause() {
        val backend = FakeChannelBackend()
        val server = AppChannelServer(
            secret, backend,
            approveSession = { _, _, _ -> PairingCheck.Invalid to null },
            completeSession = { _, _ -> false },
            controlEnabled = { true },
            allowControlInFunnel = { true },
            freeControl = { false },
            revokedEpoch = { 0L },
            clock = { now }
        )

        // Control tool with only phone:read scope -> refused:insufficient_scope
        val noScope = server.handleRequest(
            signedReq("POST", "/channel/tool/call", """{"name":"phone_click","client_id":"c1","scopes":["phone:read"]}""")
        )
        val noScopeJson = JSONObject(String(noScope.body, Charsets.UTF_8))
        assertTrue(noScopeJson.getBoolean("is_error"))
        assertTrue(noScopeJson.getString("text").contains("insufficient_scope"))

        // Sensitive app refusal
        backend.sensitiveRefusal = true
        val sens = server.handleRequest(
            signedReq("POST", "/channel/tool/call", """{"name":"phone_get_tree","client_id":"c1","scopes":["phone:read"]}""")
        )
        assertTrue(JSONObject(String(sens.body, Charsets.UTF_8)).getString("text").contains("sensitive_app_blocked"))

        // Paused refusal
        backend.sensitiveRefusal = false
        backend.paused = true
        val paused = server.handleRequest(
            signedReq("POST", "/channel/tool/call", """{"name":"phone_get_tree","client_id":"c1","scopes":["phone:read"]}""")
        )
        assertTrue(JSONObject(String(paused.body, Charsets.UTF_8)).getString("text").contains("paused"))
    }

    @Test
    fun daemonOAuthStateReadsPersistedClientsAndSurvivesTsnetReset() {
        val dir = createTempDirectory("nabd-daemon-state").toFile()
        try {
            val oauthFile = File(dir, "daemon-oauth.json")
            oauthFile.writeText(
                """{"version":1,"revoked_epoch":0,"clients":{"c1":{"client_id":"c1","name":"Muse","redirect_uris":["https://muse.example/cb"],"scope":"phone:read","created_at_ms":1700000000000,"activated":true,"token_endpoint_auth_method":"none"}}}"""
            )
            val tsnetDir = File(dir, "tsnet-state").apply { mkdirs() }
            File(tsnetDir, "tailscaled.state").writeText("node-state")

            // Resetting tsnet-state leaves daemon-oauth.json intact
            tsnetDir.deleteRecursively()
            assertFalse(tsnetDir.exists())
            val clients = DaemonOAuthState.readClientsFromFile(oauthFile)
            assertEquals(1, clients.size)
            assertEquals("Muse", clients[0].name)
            assertTrue(clients[0].activated)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun staleRevokedEpochRejectedBeforeToolExecution() {
        var toolExecuted = false
        val backend = object : FakeChannelBackend() {
            open override fun callTool(name: String, arguments: JSONObject?, call: CallContext): ToolOutcome {
                toolExecuted = true
                return super.callTool(name, arguments, call)
            }
        }
        val server = AppChannelServer(
            secret, backend,
            approveSession = { _, _, _ -> PairingCheck.Invalid to null },
            completeSession = { _, _ -> false },
            controlEnabled = { true },
            allowControlInFunnel = { true },
            freeControl = { false },
            revokedEpoch = { 3L },
            clock = { now }
        )

        // Stale epoch (1 < 3) must reject BEFORE calling backend.callTool
        val stale = server.handleRequest(
            signedReq(
                "POST",
                "/channel/tool/call",
                """{"name":"phone_get_tree","client_id":"c1","scopes":["phone:read"],"revoked_epoch":1}"""
            )
        )
        val staleJson = JSONObject(String(stale.body, Charsets.UTF_8))
        assertFalse(toolExecuted)
        assertEquals(401, staleJson.getInt("http_status"))
        assertTrue(staleJson.getBoolean("is_error"))
        assertEquals("refused:token_revoked", staleJson.getString("log_result"))
        assertEquals(3L, staleJson.getLong("revoked_epoch"))

        // Missing epoch (defaults to 0 < 3) also rejects pre-execution
        val missing = server.handleRequest(
            signedReq(
                "POST",
                "/channel/tool/call",
                """{"name":"phone_get_tree","client_id":"c1","scopes":["phone:read"]}"""
            )
        )
        assertFalse(toolExecuted)
        assertEquals(401, JSONObject(String(missing.body, Charsets.UTF_8)).getInt("http_status"))

        // Matching epoch (3 == 3) proceeds to backend.callTool
        val valid = server.handleRequest(
            signedReq(
                "POST",
                "/channel/tool/call",
                """{"name":"phone_get_tree","client_id":"c1","scopes":["phone:read"],"revoked_epoch":3}"""
            )
        )
        val validJson = JSONObject(String(valid.body, Charsets.UTF_8))
        assertTrue(toolExecuted)
        assertFalse(validJson.getBoolean("is_error"))
    }

    @Test
    fun persistentKeepAliveHandlesMultipleSignedRequestsOverOneSocket() {
        val backend = FakeChannelBackend()
        val server = AppChannelServer(
            secret, backend,
            approveSession = { _, _, _ -> PairingCheck.Invalid to null },
            completeSession = { _, _ -> false },
            controlEnabled = { true },
            allowControlInFunnel = { true },
            freeControl = { false },
            revokedEpoch = { 0L },
            clock = { System.currentTimeMillis() }
        )
        val port = server.start()
        try {
            val url = java.net.URL("http://127.0.0.1:$port/channel/state")
            // Two sequential requests using HttpURLConnection keep-alive
            repeat(2) {
                val ts = System.currentTimeMillis().toString()
                val sig = AppChannelServer.signRequest(secret, "GET", "/channel/state", ts, ByteArray(0))
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "GET"
                conn.setRequestProperty(AppChannelServer.HEADER_TS, ts)
                conn.setRequestProperty(AppChannelServer.HEADER_SIG, sig)
                assertEquals(200, conn.responseCode)
                assertEquals("keep-alive", conn.getHeaderField("Connection"))
                val body = conn.inputStream.bufferedReader().readText()
                assertTrue(JSONObject(body).getBoolean("pairing_window_open"))
            }
        } finally {
            server.stop()
        }
    }
}
