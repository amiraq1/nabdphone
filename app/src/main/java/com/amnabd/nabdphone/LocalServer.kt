package com.amnabd.nabdphone

import android.content.Context
import org.json.JSONObject
import java.net.InetAddress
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
 */
object LocalServer {
    const val PORT = 8765
    const val BASE_URL = HttpRouter.BASE_URL
    const val MCP_URL = HttpRouter.MCP_URL

    @Volatile
    var running = false

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    private var stopping = false

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var router: HttpRouter? = null

    @Synchronized
    fun start(ctx: Context) {
        if (running) return
        val activeRouter = HttpRouter(AndroidBridgeBackend(ctx.applicationContext))
        router = activeRouter
        stopping = false
        lastError = null
        thread {
            try {
                val socket = ServerSocket(PORT, 50, InetAddress.getByName("127.0.0.1"))
                serverSocket = socket
                running = true
                acceptLoop(socket, activeRouter) { running }
            } catch (e: Exception) {
                if (!stopping) {
                    lastError = "فشل بدء الخادم (المنفذ مستخدم غالبًا): ${e.javaClass.simpleName}"
                }
            } finally {
                running = false
            }
        }
    }

    @Synchronized
    fun stop() {
        stopping = true
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        router = null
    }

    /** One thread per connection: an idle or keep-alive connection can never hold up another one. */
    internal fun acceptLoop(socket: ServerSocket, activeRouter: HttpRouter, isRunning: () -> Boolean = { true }) {
        while (isRunning() && !socket.isClosed) {
            val client = socket.accept()
            thread { handleClient(client, activeRouter) }
        }
    }

    internal fun handleClient(client: Socket, activeRouter: HttpRouter) {
        try {
            client.use { c ->
                c.soTimeout = 30_000
                c.tcpNoDelay = true
                val input = c.getInputStream()
                val output = c.getOutputStream()
                val request = try {
                    HttpParser.readRequest(input) {
                        output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.UTF_8))
                        output.flush()
                    }
                } catch (e: Exception) {
                    null
                } ?: return
                val response = try {
                    activeRouter.handle(request)
                } catch (e: Exception) {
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
