package com.amnabd.nabdphone

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import kotlin.concurrent.thread

/**
 * Runs the production accept loop on a real loopback socket and talks to it like Chrome does:
 * a keep-alive style GET of the consent page, idle pre-connections, then the POST on another
 * connection. Rules out "a connection blocks the server" as the cause of a dead approve button.
 */
class LocalServerConnectionTest {
    private val redirect = "http://127.0.0.1:9999/callback"
    private val verifier = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ12"
    private val store = OAuthStore()

    private class Backend(val store: OAuthStore) : BridgeBackend, OAuthPort by store {
        override fun checkPairingCode(code: String, clientId: String, nowMs: Long) =
            if (PairingDigits.normalize(code) == "424242") PairingCheck.Ok else PairingCheck.Invalid
        override fun isPairingWindowOpen(nowMs: Long) = true
        override fun isPaused() = false
        override fun callTool(name: String, arguments: org.json.JSONObject?) = ToolOutcome(false, "{}", "ok")
        override fun logOperation(tool: String, clientId: String, result: String) {}
    }

    private var port = 0
    private val opened = mutableListOf<Socket>()
    private lateinit var clientId: String
    private val challenge: String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    @Before fun start() {
        val now = System.currentTimeMillis()
        clientId = (store.registerClient("c", listOf(redirect), "phone:read", now) as RegisterOutcome.Success).client.clientId
        port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val router = HttpRouter(Backend(store))
        assertEquals(LocalServer.StartResult.Started, LocalServer.startWith(router, port))
    }

    @After fun stop() {
        opened.forEach { try { it.close() } catch (_: Exception) {} }
        LocalServer.stop()
    }

    private fun connect(): Socket = Socket(InetAddress.getByName("127.0.0.1"), port).also {
        it.soTimeout = 5_000
        opened.add(it)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun query() = "client_id=${enc(clientId)}&redirect_uri=${enc(redirect)}&response_type=code&scope=phone%3Aread" +
        "&code_challenge=${enc(challenge)}&code_challenge_method=S256&state=xyz"

    private fun roundTrip(s: Socket, request: String): String {
        s.getOutputStream().write(request.toByteArray(Charsets.UTF_8))
        s.getOutputStream().flush()
        return String(s.getInputStream().readBytes(), Charsets.UTF_8) // server answers "Connection: close"
    }

    private fun get() = "GET /oauth/authorize?${query()} HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: keep-alive\r\n\r\n"

    private fun post(code: String): String {
        val body = query().replace("&state=xyz", "") + "&pairing_code=$code&action=approve&state=xyz"
        return "POST /oauth/authorize HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/x-www-form-urlencoded\r\n" +
            "Content-Length: ${body.toByteArray().size}\r\nConnection: keep-alive\r\n\r\n$body"
    }

    @Test fun postIsAnsweredWhileOtherConnectionsAreIdle() {
        // Chrome pre-connects: sockets that open and send nothing must not block anything else.
        repeat(3) { connect() }
        val page = roundTrip(connect(), get())
        assertTrue(page.startsWith("HTTP/1.1 200"))
        assertTrue(page.contains("form-action 'self' http://127.0.0.1:9999"))

        val started = System.nanoTime()
        val resp = roundTrip(connect(), post("424242"))
        assertTrue("answered promptly", (System.nanoTime() - started) / 1_000_000 < 3_000)
        assertTrue(resp, resp.startsWith("HTTP/1.1 302"))
        assertTrue(resp, resp.contains("Location: http://127.0.0.1:9999/callback?code="))
        assertTrue(resp.contains("state=xyz"))
    }

    @Test fun aHalfSentRequestOnAnotherConnectionDoesNotBlockThePost() {
        val stuck = connect()
        stuck.getOutputStream().write("POST /oauth/authorize HTTP/1.1\r\nContent-Length: 500\r\n\r\npartial".toByteArray())
        stuck.getOutputStream().flush()
        val resp = roundTrip(connect(), post("424242"))
        assertTrue(resp, resp.startsWith("HTTP/1.1 302"))
    }

    @Test fun postOnTheSameSocketAsTheGetIsHandledOrClosedCleanly() {
        // Server says "Connection: close"; a client that reuses the socket must get EOF, not a hang.
        val s = connect()
        val first = roundTrip(s, get())
        assertTrue(first.contains("Connection: close"))
        val second = try {
            s.getOutputStream().write(post("424242").toByteArray()); s.getOutputStream().flush()
            s.getInputStream().readBytes().size
        } catch (_: java.io.IOException) { 0 }
        assertEquals(0, second)
    }
}
