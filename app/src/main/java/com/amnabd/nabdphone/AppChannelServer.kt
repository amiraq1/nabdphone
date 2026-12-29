package com.amnabd.nabdphone

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * Authenticated, HMAC-SHA256-sealed local loopback channel between `funnel-daemon` and the
 * Android app. Bound to 127.0.0.1:0 (ephemeral port). Every inbound request and outbound
 * response is signed with the per-run [channelSecret] and bounded by a 60s timestamp window.
 */
class AppChannelServer(
    private val channelSecret: String,
    private val backend: BridgeBackend,
    private val approveSession: (code: String, clientId: String, nowMs: Long) -> Pair<PairingCheck, String?>,
    private val completeSession: (clientId: String, sessionId: String) -> Boolean,
    private val controlEnabled: () -> Boolean,
    private val allowControlInFunnel: () -> Boolean,
    private val freeControl: () -> Boolean,
    private val revokedEpoch: () -> Long,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private var serverSocket: ServerSocket? = null
    private var executor: ThreadPoolExecutor? = null
    private var acceptThread: Thread? = null

    val port: Int
        get() = serverSocket?.localPort ?: -1

    @Synchronized
    fun start(): Int {
        if (serverSocket != null) return port
        val sock = ServerSocket()
        sock.reuseAddress = true
        sock.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 32)
        val factory = ThreadFactory { r -> Thread(r, "nabd-channel").apply { isDaemon = true } }
        val pool = ThreadPoolExecutor(
            4, 4, 30, TimeUnit.SECONDS,
            ArrayBlockingQueue(16), factory,
            ThreadPoolExecutor.AbortPolicy()
        )
        pool.allowCoreThreadTimeOut(true)
        serverSocket = sock
        executor = pool
        acceptThread = thread(name = "nabd-channel-accept", isDaemon = true) { acceptLoop(sock, pool) }
        return sock.localPort
    }

    @Synchronized
    fun stop() {
        val sock = serverSocket
        serverSocket = null
        val t = acceptThread
        acceptThread = null
        try { sock?.close() } catch (_: Exception) {}
        executor?.shutdownNow()
        executor = null
        try { t?.join(500) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    private fun acceptLoop(sock: ServerSocket, pool: ThreadPoolExecutor) {
        while (!sock.isClosed) {
            val client = try {
                sock.accept()
            } catch (_: Exception) {
                break
            }
            try {
                pool.execute { handleConnection(client) }
            } catch (_: Exception) {
                try { client.close() } catch (_: Exception) {}
            }
        }
    }

    private fun handleConnection(client: Socket) {
        try {
            client.use { c ->
                c.soTimeout = 30_000
                c.tcpNoDelay = true
                val input = c.getInputStream().buffered()
                val out = c.getOutputStream()
                var served = 0
                while (served < MAX_KEEP_ALIVE_REQUESTS) {
                    val req = HttpParser.readRequest(input) ?: break
                    val clientWantsClose = req.header("Connection")?.equals("close", ignoreCase = true) == true
                    val badFraming = req.malformed || req.bodyTooLarge
                    val resp = handleRequest(req)
                    val keepAlive = !clientWantsClose && !badFraming && resp.status < 400 && served + 1 < MAX_KEEP_ALIVE_REQUESTS
                    out.write(resp.toBytes(keepAlive = keepAlive))
                    out.flush()
                    served++
                    if (!keepAlive) break
                }
            }
        } catch (_: Exception) {
        }
    }

    internal fun handleRequest(req: HttpRequest): HttpResponse {
        val tsHeader = req.header(HEADER_TS)?.trim()
        val sigHeader = req.header(HEADER_SIG)?.trim()
        val ts = tsHeader?.toLongOrNull() ?: return signedJson(403, JSONObject().put("error", "untrusted_channel"))
        val now = clock()
        if (kotlin.math.abs(now - ts) > MAX_SKEW_MS) {
            return signedJson(403, JSONObject().put("error", "stale_channel_request"))
        }
        val expectedSig = signRequest(channelSecret, req.method, req.path, tsHeader, req.body)
        if (sigHeader == null || !constantTimeEqualsHex(expectedSig, sigHeader)) {
            return signedJson(403, JSONObject().put("error", "invalid_channel_signature"))
        }

        return when {
            req.method == "GET" && req.path == "/channel/state" -> handleState(now)
            req.method == "POST" && req.path == "/channel/pairing/approve" -> handleApprove(req, now)
            req.method == "POST" && req.path == "/channel/pairing/complete" -> handleComplete(req)
            req.method == "POST" && req.path == "/channel/tool/call" -> handleToolCall(req)
            req.method == "POST" && req.path == "/channel/log" -> handleLog(req)
            else -> signedJson(404, JSONObject().put("error", "not_found"))
        }
    }

    private fun handleState(now: Long): HttpResponse = signedJson(
        200,
        JSONObject()
            .put("pairing_window_open", backend.isPairingWindowOpen(now))
            .put("paused", backend.isPaused())
            .put("control_enabled", controlEnabled())
            .put("allow_control_in_funnel", allowControlInFunnel())
            .put("free_control", freeControl())
            .put("revoked_epoch", revokedEpoch())
    )

    private fun isStaleRevokedEpoch(req: HttpRequest, json: JSONObject?): Long? {
        val currentEpoch = revokedEpoch()
        if (currentEpoch <= 0L) return null
        val presentedEpoch = when {
            json != null && json.has("revoked_epoch") -> json.optLong("revoked_epoch", 0L)
            else -> req.header(HEADER_REVOKED_EPOCH)?.trim()?.toLongOrNull() ?: 0L
        }
        return if (presentedEpoch < currentEpoch) currentEpoch else null
    }

    private fun handleApprove(req: HttpRequest, now: Long): HttpResponse {
        val json = try { JSONObject(req.bodyText()) } catch (_: Exception) {
            return signedJson(400, JSONObject().put("error", "invalid_json"))
        }
        isStaleRevokedEpoch(req, json)?.let { currentEpoch ->
            return signedJson(
                200,
                JSONObject()
                    .put("ok", false)
                    .put("status", "revoked")
                    .put("revoked_epoch", currentEpoch)
            )
        }
        val code = json.optString("pairing_code", "")
        val clientId = json.optString("client_id", "")
        val (check, sessionId) = approveSession(code, clientId, now)
        val body = JSONObject().put("revoked_epoch", revokedEpoch())
        when (check) {
            is PairingCheck.Ok -> body.put("ok", true).put("session_id", sessionId ?: "")
            is PairingCheck.Locked -> body.put("ok", false).put("status", "locked").put("retry_after_ms", check.retryAfterMs)
            is PairingCheck.Unavailable -> body.put("ok", false).put("status", "unavailable")
            is PairingCheck.Expired -> body.put("ok", false).put("status", "expired")
            is PairingCheck.Conflict -> body.put("ok", false).put("status", "conflict")
            is PairingCheck.StorageFailed -> body.put("ok", false).put("status", "storage_failed")
            is PairingCheck.Invalid -> body.put("ok", false).put("status", "invalid")
        }
        return signedJson(200, body)
    }

    private fun handleComplete(req: HttpRequest): HttpResponse {
        val json = try { JSONObject(req.bodyText()) } catch (_: Exception) {
            return signedJson(400, JSONObject().put("error", "invalid_json"))
        }
        isStaleRevokedEpoch(req, json)?.let { currentEpoch ->
            return signedJson(
                200,
                JSONObject()
                    .put("ok", false)
                    .put("reason", "token_revoked")
                    .put("revoked_epoch", currentEpoch)
            )
        }
        val clientId = json.optString("client_id", "")
        val sessionId = json.optString("session_id", "")
        val ok = completeSession(clientId, sessionId)
        val body = JSONObject().put("ok", ok).put("revoked_epoch", revokedEpoch())
        if (!ok) body.put("reason", "stale_session")
        return signedJson(200, body)
    }

    private fun handleToolCall(req: HttpRequest): HttpResponse {
        val json = try { JSONObject(req.bodyText()) } catch (_: Exception) {
            return signedJson(400, JSONObject().put("error", "invalid_json"))
        }
        val name = json.optString("name", "")
        val clientId = json.optString("client_id", "")
        val scopesArr = json.optJSONArray("scopes") ?: JSONArray()
        val scopes = linkedSetOf<String>()
        for (i in 0 until scopesArr.length()) {
            scopesArr.optString(i).takeIf { it.isNotBlank() }?.let { scopes.add(it) }
        }
        if (name !in ToolsDispatcher.ALL_TOOLS) {
            return signedJson(400, JSONObject().put("error", "unknown_tool"))
        }
        isStaleRevokedEpoch(req, json)?.let { currentEpoch ->
            backend.logOperation(name, clientId, "refused:token_revoked")
            return signedJson(
                200,
                JSONObject()
                    .put("http_status", 401)
                    .put("is_error", true)
                    .put("text", ToolsDispatcher.refusalText("token_revoked"))
                    .put("log_result", "refused:token_revoked")
                    .put("revoked_epoch", currentEpoch)
            )
        }
        ToolsDispatcher.scopeRefusal(name, scopes)?.let { reason ->
            backend.logOperation(name, clientId, "refused:$reason")
            return signedJson(
                200,
                JSONObject()
                    .put("http_status", 200)
                    .put("is_error", true)
                    .put("text", ToolsDispatcher.refusalText(reason))
                    .put("log_result", "refused:$reason")
                    .put("revoked_epoch", revokedEpoch())
            )
        }
        val args = if (json.has("arguments") && !json.isNull("arguments")) json.optJSONObject("arguments") else null
        val outcome = backend.callTool(name, args, CallContext(clientId, scopes))
        backend.logOperation(name, clientId, outcome.logResult)
        val httpStatus = if (outcome.logResult == "refused:approval_flood") 429 else 200
        val resp = JSONObject()
            .put("http_status", httpStatus)
            .put("is_error", outcome.isError)
            .put("text", outcome.text)
            .put("log_result", outcome.logResult)
            .put("revoked_epoch", revokedEpoch())
        outcome.imageJpegBase64?.let { resp.put("image_jpeg_base64", it) }
        return signedJson(200, resp)
    }

    private fun handleLog(req: HttpRequest): HttpResponse {
        val json = try { JSONObject(req.bodyText()) } catch (_: Exception) {
            return signedJson(400, JSONObject().put("error", "invalid_json"))
        }
        backend.logOperation(
            json.optString("tool", ""),
            json.optString("client_id", ""),
            json.optString("result", "")
        )
        return signedJson(200, JSONObject().put("ok", true))
    }

    private fun signedJson(status: Int, body: JSONObject): HttpResponse {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val ts = clock().toString()
        val sig = signResponse(channelSecret, status, ts, bytes)
        return HttpResponse(
            status = status,
            headers = mapOf(
                "Content-Type" to "application/json; charset=utf-8",
                HEADER_TS to ts,
                HEADER_SIG to sig
            ),
            body = bytes
        )
    }

    companion object {
        const val HEADER_TS = "X-Nabd-Channel-Ts"
        const val HEADER_SIG = "X-Nabd-Channel-Sig"
        const val HEADER_REVOKED_EPOCH = "X-Nabd-Revoked-Epoch"
        private const val MAX_SKEW_MS = 60_000L
        private const val MAX_KEEP_ALIVE_REQUESTS = 64

        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        internal fun toHexLower(bytes: ByteArray): String {
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = HEX_CHARS[v ushr 4]
                out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(out)
        }

        fun sha256Hex(bytes: ByteArray): String =
            toHexLower(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun signRequest(secret: String, method: String, path: String, ts: String, body: ByteArray): String =
            hmacHex(secret, "${method.uppercase()}\n$path\n$ts\n${sha256Hex(body)}")

        fun signResponse(secret: String, status: Int, ts: String, body: ByteArray): String =
            hmacHex(secret, "$status\n$ts\n${sha256Hex(body)}")

        private fun hmacHex(secret: String, data: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            return toHexLower(mac.doFinal(data.toByteArray(Charsets.UTF_8)))
        }

        private fun constantTimeEqualsHex(a: String, b: String): Boolean {
            val ab = a.lowercase().toByteArray(Charsets.UTF_8)
            val bb = b.lowercase().toByteArray(Charsets.UTF_8)
            return MessageDigest.isEqual(ab, bb)
        }
    }
}
