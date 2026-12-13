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
}
