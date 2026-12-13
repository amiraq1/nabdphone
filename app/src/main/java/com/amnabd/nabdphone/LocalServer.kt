package com.amnabd.nabdphone

import android.content.Context
import java.net.ServerSocket
import java.net.InetAddress
import kotlin.concurrent.thread

/**
 * loopback-only HTTP server.
 * JUSTIFICATION: plain ServerSocket chosen over adding NanoHTTPD dependency;
 * binds 127.0.0.1 only, no cleartext beyond loopback.
 * Phase 2 stub: accepts connections, serves minimal responses.
 * Real MCP/OAuth handlers are UNVERIFIED on device.
 */
object LocalServer {
    @Volatile var running = false
    private var socket: ServerSocket? = null

    fun start(ctx: Context) {
        if (running) return
        thread {
            try {
                val s = ServerSocket(8765, 50, InetAddress.getByName("127.0.0.1"))
                socket = s; running = true
                while (running && !s.isClosed) {
                    val client = s.accept()
                    thread {
                        client.use { c ->
                            val req = c.getInputStream().readBytes()
                            val resp = "HTTP/1.1 501 Not Implemented\r\nContent-Length: 0\r\n\r\n"
                            c.getOutputStream().write(resp.toByteArray())
                        }
                    }
                }
            } catch (e: Exception) { running = false }
        }
    }
    fun stop() { running = false; try { socket?.close() } catch (_: Exception) {}; socket = null }
}