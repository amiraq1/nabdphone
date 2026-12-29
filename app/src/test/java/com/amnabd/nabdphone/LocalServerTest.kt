package com.amnabd.nabdphone

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/** F-07 (honest server state) and F-01 (a hostile request never stops the accept loop). */
class LocalServerTest {
    private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")

    /** A backend that must never be called: these tests only touch routes that need no backend. */
    private val router = HttpRouter(
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(BridgeBackend::class.java)) { _, m, _ ->
            throw UnsupportedOperationException(m.name)
        } as BridgeBackend
    )

    @After fun stop() = LocalServer.stop()

    private fun freePort(): Int = ServerSocket(0, 1, loopback).use { it.localPort }

    @Test fun bindFailureOnAnOccupiedPortIsReportedAndNotRunning() {
        ServerSocket(0, 1, loopback).use { blocker ->
            val result = LocalServer.startWith(router, blocker.localPort)
            assertTrue(result is LocalServer.StartResult.Failed)
            assertFalse(LocalServer.running)
            assertNotNull(LocalServer.lastError)
            assertTrue(LocalServer.lastError!!.contains("${blocker.localPort}"))
        }
    }

    @Test fun runningTracksTheRealSocket() {
        val port = freePort()
        assertFalse(LocalServer.running)
        assertEquals(LocalServer.StartResult.Started, LocalServer.startWith(router, port))
        assertTrue(LocalServer.running)
        assertNull(LocalServer.lastError)
        LocalServer.stop()
        assertFalse(LocalServer.running)
        // A fresh start after stop works (no stale flag from the old accept thread).
        assertEquals(LocalServer.StartResult.Started, LocalServer.startWith(router, port))
        assertTrue(LocalServer.running)
    }

    @Test fun failedStartClearsAnEarlierErrorOnSuccess() {
        ServerSocket(0, 1, loopback).use { blocker -> LocalServer.startWith(router, blocker.localPort) }
        assertNotNull(LocalServer.lastError)
        assertEquals(LocalServer.StartResult.Started, LocalServer.startWith(router, freePort()))
        assertNull(LocalServer.lastError)
    }

    private fun get(port: Int, path: String): String =
        Socket(loopback, port).use { s ->
            s.soTimeout = 10_000
            s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
            s.getOutputStream().flush()
            String(s.getInputStream().readBytes(), Charsets.UTF_8)
        }

    @Test fun hostileChunkedRequestGets413AndTheServerKeepsServing() {
        val port = freePort()
        assertEquals(LocalServer.StartResult.Started, LocalServer.startWith(router, port))
        Socket(loopback, port).use { s ->
            s.soTimeout = 10_000
            val out = s.getOutputStream()
            out.write(
                ("POST /oauth/register HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n" +
                    "Transfer-Encoding: chunked\r\n\r\n7fffffff\r\n").toByteArray()
            )
            out.flush()
            val response = String(s.getInputStream().readBytes(), Charsets.UTF_8)
            assertTrue(response, response.startsWith("HTTP/1.1 413"))
        }
        assertTrue(LocalServer.running)
        val ok = get(port, "/.well-known/oauth-protected-resource")
        assertTrue(ok, ok.startsWith("HTTP/1.1 200"))
    }

    @Test fun serverTimingOnlyForAuthenticatedRequests() {
        // Backend that validates exactly one token; everything else is refused/unused.
        val authRouter = HttpRouter(
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(BridgeBackend::class.java)) { _, m, args ->
                when (m.name) {
                    "validateAccessToken" ->
                        if (args[0] == "good") AccessOutcome.Valid("client", "phone:read", Long.MAX_VALUE)
                        else AccessOutcome.Invalid("bad_token")
                    "isPaused" -> false
                    "logOperation" -> Unit
                    else -> throw UnsupportedOperationException(m.name)
                }
            } as BridgeBackend
        )
        val port = freePort()
        assertEquals(LocalServer.StartResult.Started, LocalServer.startWith(authRouter, port))
        fun raw(request: String): String = Socket(loopback, port).use { s ->
            s.soTimeout = 10_000
            s.getOutputStream().write(request.toByteArray())
            s.getOutputStream().flush()
            String(s.getInputStream().readBytes(), Charsets.UTF_8)
        }
        // Anonymous on a public route: no timing header at all.
        val anon = get(port, "/.well-known/oauth-protected-resource")
        assertTrue(anon, anon.startsWith("HTTP/1.1 200"))
        assertFalse(anon, anon.contains("Server-Timing:"))
        // Wrong token on a public route (route never validates it, still 200): no timing.
        val wrongToken = raw(
            "GET /.well-known/oauth-protected-resource HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
                "Authorization: Bearer wrong\r\n\r\n"
        )
        assertTrue(wrongToken, wrongToken.startsWith("HTTP/1.1 200"))
        assertFalse(wrongToken, wrongToken.contains("Server-Timing:"))
        // Wrong token on /mcp (401): no timing.
        val ping = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
        val refused = raw(
            "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n" +
                "Authorization: Bearer wrong\r\nContent-Length: ${ping.length}\r\n\r\n$ping"
        )
        assertTrue(refused, refused.startsWith("HTTP/1.1 401"))
        assertFalse(refused, refused.contains("Server-Timing:"))
        // Validated token on /mcp: full split, queue included.
        val authed = raw(
            "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n" +
                "Authorization: Bearer good\r\nContent-Length: ${ping.length}\r\n\r\n$ping"
        )
        assertTrue(authed, authed.startsWith("HTTP/1.1 200"))
        val timing = authed.lineSequence().firstOrNull { it.startsWith("Server-Timing:") }
        assertNotNull(authed, timing)
        assertTrue(timing!!, timing.contains("queue;dur="))
        assertTrue(timing, timing.contains("parse;dur="))
        assertTrue(timing, timing.contains("route;dur="))
        assertTrue(timing, timing.contains("total;dur="))
    }

    @Test fun serverTimingAbsentWhenDisallowed() {
        val authRouter = HttpRouter(
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(BridgeBackend::class.java)) { _, m, args ->
                when (m.name) {
                    "validateAccessToken" ->
                        if (args[0] == "good") AccessOutcome.Valid("client", "phone:read", Long.MAX_VALUE)
                        else AccessOutcome.Invalid("bad_token")
                    "isPaused" -> false
                    "logOperation" -> Unit
                    else -> throw UnsupportedOperationException(m.name)
                }
            } as BridgeBackend
        )
        val port = freePort()
        val config = LocalServer.Config(allowServerTiming = { false })
        assertEquals(LocalServer.StartResult.Started, LocalServer.startWith(authRouter, port, config))
        val ping = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
        val resp = Socket(loopback, port).use { s ->
            s.soTimeout = 10_000
            s.getOutputStream().write(
                ("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n" +
                    "Authorization: Bearer good\r\nContent-Length: ${ping.length}\r\n\r\n$ping").toByteArray()
            )
            s.getOutputStream().flush()
            String(s.getInputStream().readBytes(), Charsets.UTF_8)
        }
        assertTrue(resp, resp.startsWith("HTTP/1.1 200"))
        assertFalse(resp, resp.contains("Server-Timing:"))
    }

    @Test fun overloadGets503InsteadOfNewThreads() {
        val port = freePort()
        val config = LocalServer.Config(maxThreads = 2, queueSize = 1, requestDeadlineMs = 5_000)
        assertEquals(LocalServer.StartResult.Started, LocalServer.startWith(router, port, config))
        // Two idle connections occupy both workers and one waits in the queue.
        val idle = (1..3).map { Socket(loopback, port) }
        try {
            Thread.sleep(300)
            Socket(loopback, port).use { s ->
                s.soTimeout = 5_000
                val response = String(s.getInputStream().readBytes(), Charsets.UTF_8)
                assertTrue(response, response.startsWith("HTTP/1.1 503"))
                assertTrue(response, response.contains("Retry-After: 1"))
            }
            assertTrue(LocalServer.running)
        } finally {
            idle.forEach { it.close() }
        }
        // Once the idle clients are gone the server serves again.
        Thread.sleep(300)
        val ok = get(port, "/.well-known/oauth-protected-resource")
        assertTrue(ok, ok.startsWith("HTTP/1.1 200"))
    }

    @Test fun slowlorisIsCutOffByTheTotalRequestDeadline() {
        val port = freePort()
        val config = LocalServer.Config(requestDeadlineMs = 1_000)
        assertEquals(LocalServer.StartResult.Started, LocalServer.startWith(router, port, config))
        val started = System.currentTimeMillis()
        var closedAfterMs = -1L
        Socket(loopback, port).use { s ->
            s.soTimeout = 500
            val out = s.getOutputStream()
            val input = s.getInputStream()
            out.write("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Slow: ".toByteArray())
            out.flush()
            // One byte every 200 ms never trips a per-read timeout; only the total deadline can stop it.
            loop@ for (i in 0 until 40) {
                try {
                    out.write('a'.code)
                    out.flush()
                } catch (_: Exception) {
                    closedAfterMs = System.currentTimeMillis() - started
                    break@loop
                }
                try {
                    if (input.read() == -1) {
                        closedAfterMs = System.currentTimeMillis() - started
                        break@loop
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    // nothing yet
                }
                Thread.sleep(200)
            }
        }
        assertTrue("connection was never cut off", closedAfterMs >= 0)
        assertTrue("cut off after $closedAfterMs ms", closedAfterMs in 800..4_000)
        assertTrue(LocalServer.running)
    }
}