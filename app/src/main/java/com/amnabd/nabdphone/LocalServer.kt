package com.amnabd.nabdphone

import android.content.Context
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Loopback-only HTTP server on 127.0.0.1:8765.
 *
 * JUSTIFICATION for plain ServerSocket over NanoHTTPD: no extra dependency, the
 * request/response surface here is small (bounded headers/body, one request per
 * connection), and parsing/routing live in pure, unit-tested HttpCore/HttpRouter.
 * Binding 127.0.0.1 only means nothing is reachable off-device; the INTERNET
 * permission is required by Android for any socket server, even loopback, and is
 * not used for external calls in this phase (see AndroidManifest).
 *
 * Endpoints: POST /mcp (MCP JSON-RPC, bearer auth), /.well-known discovery,
 * /oauth/register, /oauth/authorize (consent page), /oauth/token, /oauth/revoke.
 *
 * State: [running] is derived from the actual ServerSocket (bound and open), so a failed
 * bind (for example another app already holds the port) is reported as not running, with
 * the reason in [lastError], instead of a separate flag claiming otherwise.
 */
object LocalServer {
    const val PORT = 8765
    const val BASE_URL = HttpRouter.BASE_URL
    const val MCP_URL = HttpRouter.MCP_URL

    sealed interface StartResult {
        object Started : StartResult
        data class Failed(val reason: String) : StartResult
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var lastError: String? = null
        private set

    val running: Boolean
        get() = serverSocket?.let { it.isBound && !it.isClosed } == true

    /** Binds synchronously; call from a worker thread, not the main thread. */
    fun start(ctx: Context): StartResult =
        startWith(HttpRouter(AndroidBridgeBackend(ctx.applicationContext)))

    /** Context-free entry point (used by tests): binds 127.0.0.1:[port] and starts accepting. */
    @Synchronized
    fun startWith(router: HttpRouter, port: Int = PORT): StartResult {
        if (running) return StartResult.Started
        lastError = null
        val socket = ServerSocket()
        try {
            socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 50)
        } catch (e: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            serverSocket = null
            val reason = "تعذّر ربط 127.0.0.1:$port (المنفذ مشغول بتطبيق آخر أو الربط مرفوض): ${e.javaClass.simpleName}"
            lastError = reason
            return StartResult.Failed(reason)
        }
        serverSocket = socket
        thread(name = "nabd-accept") { acceptLoop(socket, router) }
        return StartResult.Started
    }

    @Synchronized
    fun stop() {
        val socket = serverSocket
        serverSocket = null
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }

    private fun acceptLoop(socket: ServerSocket, router: HttpRouter) {
        try {
            while (!socket.isClosed) {
                val client = socket.accept()
                thread { handleClient(client, router) }
            }
        } catch (e: Exception) {
            // A deliberate stop() clears serverSocket first, so only unexpected failures are recorded.
            if (serverSocket === socket) {
                lastError = "توقف الخادم بشكل غير متوقع: ${e.javaClass.simpleName}"
            }
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            synchronized(this) {
                if (serverSocket === socket) serverSocket = null
            }
        }
    }

    private fun handleClient(client: Socket, activeRouter: HttpRouter) {
        try {
            client.use { c ->
                c.soTimeout = 30_000
                c.tcpNoDelay = true
                val input = c.getInputStream()
                val output = c.getOutputStream()
                // Throwable, not Exception: an OutOfMemoryError from one hostile request must close
                // that connection only and must never take the process (and the bridge) down.
                val request = try {
                    HttpParser.readRequest(input) {
                        output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.UTF_8))
                        output.flush()
                    }
                } catch (e: Throwable) {
                    null
                } ?: return
                val response = try {
                    activeRouter.handle(request)
                } catch (e: Throwable) {
                    HttpResponse.json(
                        500,
                        JSONObject().put("error", "internal_error").put("error_description", "internal error")
                    )
                }
                try {
                    output.write(response.toBytes())
                    output.flush()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
            // Client went away mid-request; nothing to log (no screen content involved).
        }
    }
}
