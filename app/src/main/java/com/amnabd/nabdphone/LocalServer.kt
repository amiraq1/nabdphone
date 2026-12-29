package com.amnabd.nabdphone

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Loopback-only HTTP server on 127.0.0.1:8765. It is also the upstream of the Tailscale helper,
 * which is why it now enforces resource limits:
 *
 * - a fixed worker pool with a short queue; when both are full the connection gets `503`
 *   instead of a new thread (no unbounded thread growth);
 * - a total deadline for reading a request (not only a per-read timeout), so a client sending one
 *   byte per second (Slowloris) is cut off;
 * - a hard cap on connection lifetime, which also bounds a client that never reads its response.
 *
 * Endpoints: POST /mcp (MCP JSON-RPC, bearer auth), /.well-known discovery,
 * /oauth/register, /oauth/authorize (consent page), /oauth/token, /oauth/revoke.
 *
 * State: [running] is derived from the real ServerSocket (bound and open); a failed bind is
 * reported as not running, with the reason in [lastError].
 */
object LocalServer {
    const val PORT = 8765
    const val BASE_URL = HttpRouter.BASE_URL
    const val MCP_URL = HttpRouter.MCP_URL

    data class Config(
        val maxThreads: Int = 8,
        val queueSize: Int = 16,
        /** Total time allowed to receive one complete request. */
        val requestDeadlineMs: Long = 10_000,
        /** Longest a connection may live, including producing and writing the response. */
        val connectionMaxMs: Long = 150_000,
        /** Monotonic clock in nanoseconds; uses SystemClock.elapsedRealtimeNanos() on Android. */
        val monotonicNanos: () -> Long = { System.nanoTime() },
        /** Gates Server-Timing emission: loopback-only or debug builds, never Funnel/Tailnet. */
        val allowServerTiming: () -> Boolean = { true }
    )

    sealed interface StartResult {
        object Started : StartResult
        data class Failed(val reason: String) : StartResult
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    private var executor: ThreadPoolExecutor? = null
    private var watchdog: ScheduledExecutorService? = null
    private var acceptThread: Thread? = null

    @Volatile
    var lastError: String? = null
        private set

    val running: Boolean
        get() = serverSocket?.let { it.isBound && !it.isClosed } == true

    /** Binds synchronously; call from a worker thread, not the main thread. */
    fun start(ctx: Context): StartResult {
        val appCtx = ctx.applicationContext
        val router = HttpRouter(
            AndroidBridgeBackend(appCtx),
            isRemoteModeActive = { Prefs.netMode(appCtx).external },
            remoteTunnelHost = { TunnelSupervisor.readyHost() }
        )
        val config = Config(
            monotonicNanos = { SystemClock.elapsedRealtimeNanos() },
            allowServerTiming = { !Prefs.netMode(appCtx).external || BuildConfig.DEBUG }
        )
        return startWith(router, config = config)
    }

    /** Context-free entry point (used by tests): binds 127.0.0.1:[port] and starts accepting. */
    @Synchronized
    fun startWith(router: HttpRouter, port: Int = PORT, config: Config = Config()): StartResult {
        if (running) return StartResult.Started
        lastError = null
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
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
        val factory = ThreadFactory { r -> Thread(r, "nabd-worker").apply { isDaemon = true } }
        val pool = ThreadPoolExecutor(
            config.maxThreads, config.maxThreads, 30, TimeUnit.SECONDS,
            ArrayBlockingQueue(config.queueSize), factory,
            RejectedExecutionHandler { task, _ -> (task as? ClientTask)?.rejectBusy() }
        )
        pool.allowCoreThreadTimeOut(true)
        executor = pool
        watchdog = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "nabd-watchdog").apply { isDaemon = true } }
        serverSocket = socket
        acceptThread = thread(name = "nabd-accept") { acceptLoop(socket, router, pool, config) }
        return StartResult.Started
    }

    fun stop() {
        val threadToJoin: Thread?
        synchronized(this) {
            val socket = serverSocket
            serverSocket = null
            threadToJoin = acceptThread
            acceptThread = null
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            // Connections still waiting in the queue would otherwise never be closed.
            executor?.shutdownNow()?.forEach { (it as? ClientTask)?.rejectBusy() }
            executor = null
            watchdog?.shutdownNow()
            watchdog = null
        }
        // Wait outside the lock so acceptLoop's finally block cannot deadlock on `this`.
        try {
            threadToJoin?.join(1_000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun acceptLoop(socket: ServerSocket, router: HttpRouter, pool: ThreadPoolExecutor, config: Config) {
        try {
            while (!socket.isClosed) {
                val client = socket.accept()
                // Accept time is the timing origin: queue wait before a worker picks the
                // connection up must be visible, not hidden before handle() starts.
                val acceptedNs = config.monotonicNanos()
                val limit = synchronized(this) { watchdog }
                pool.execute(ClientTask(client, router, config, limit, acceptedNs))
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

    private class ClientTask(
        private val client: Socket,
        private val router: HttpRouter,
        private val config: Config,
        private val watchdog: ScheduledExecutorService?,
        private val acceptedNs: Long = System.nanoTime()
    ) : Runnable {

        fun rejectBusy() {
            try {
                client.use { c ->
                    c.soTimeout = 1_000
                    val body = "{\"error\":\"temporarily_unavailable\",\"error_description\":\"server busy\"}"
                    c.getOutputStream().write(
                        ("HTTP/1.1 503 Service Unavailable\r\nRetry-After: 1\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body").toByteArray()
                    )
                    c.getOutputStream().flush()
                }
            } catch (_: Exception) {
            }
        }

        override fun run() {
            var cut: ScheduledFuture<*>? = null
            try {
                // Hard lifetime cap: closing the socket also unblocks a stuck write.
                cut = try {
                    watchdog?.schedule({ try { client.close() } catch (_: Exception) {} }, config.connectionMaxMs, TimeUnit.MILLISECONDS)
                } catch (_: Exception) {
                    null
                }
                handle()
            } finally {
                cut?.cancel(false)
                try {
                    client.close()
                } catch (_: Exception) {
                }
            }
        }

        private fun handle() {
            // Timing split for latency diagnosis, origin at accept(): queue = accept ->
            // worker start, parse = worker start -> request fully read, route = router/tool
            // execution -> response ready. Reported in the standard Server-Timing header,
            // durations only, never request or screen content.
            val startedNs = config.monotonicNanos()
            try {
                client.tcpNoDelay = true
                val output = client.getOutputStream()
                // Buffered so line parsing does not cost one socket read per byte.
                val input = DeadlineInputStream(client, client.getInputStream(), config.requestDeadlineMs, config.monotonicNanos).buffered()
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
                val parsedNs = config.monotonicNanos()
                val response = try {
                    router.handle(request)
                } catch (e: Throwable) {
                    HttpResponse.json(
                        500,
                        JSONObject().put("error", "internal_error").put("error_description", "internal error")
                    )
                }
                val routedNs = config.monotonicNanos()
                // Funnel is public: timing goes only to loopback authenticated requests (or debug builds),
                // never on Funnel/Tailnet responses, and never on unauthenticated/rejected requests.
                val emitTiming = request.authenticated &&
                    client.inetAddress.isLoopbackAddress &&
                    config.allowServerTiming()
                val timed = if (!emitTiming) response else HttpResponse(
                    response.status,
                    LinkedHashMap(response.headers).apply {
                        put(
                            "Server-Timing",
                            String.format(
                                Locale.ROOT,
                                "queue;dur=%.2f, parse;dur=%.2f, route;dur=%.2f, total;dur=%.2f",
                                (startedNs - acceptedNs) / 1_000_000.0,
                                (parsedNs - startedNs) / 1_000_000.0,
                                (routedNs - parsedNs) / 1_000_000.0,
                                (routedNs - acceptedNs) / 1_000_000.0
                            )
                        )
                    },
                    response.body
                )
                try {
                    output.write(timed.toBytes())
                    output.flush()
                } catch (_: Exception) {
                }
            } catch (_: Exception) {
                // Client went away mid-request; nothing to log (no screen content involved).
            }
        }
    }

    /**
     * Enforces one overall deadline for reading the request: before every read the socket timeout
     * is set to the time left (at most 10 s per read), and once the deadline has passed the read fails.
     */
    private class DeadlineInputStream(
        private val socket: Socket,
        private val inner: InputStream,
        totalMs: Long,
        private val monotonicNanos: () -> Long
    ) : InputStream() {
        private val deadlineNs = monotonicNanos() + totalMs * 1_000_000
        private var lastSetMs = -1L

        private fun arm() {
            val leftMs = (deadlineNs - monotonicNanos()) / 1_000_000
            if (leftMs <= 0) throw SocketTimeoutException("request deadline exceeded")
            val want = minOf(leftMs, 10_000L)
            if (lastSetMs < 0 || kotlin.math.abs(want - lastSetMs) > 250 || want < 250) {
                socket.soTimeout = want.toInt().coerceAtLeast(1)
                lastSetMs = want
            }
        }

        override fun read(): Int {
            arm()
            return inner.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            arm()
            return inner.read(b, off, len)
        }
    }
}
