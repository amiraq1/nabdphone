package com.amnabd.nabdphone

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Android implementation of BridgeBackend used by LocalServer.
 *
 * - Auth delegates to PersistentOAuthStore (hashed storage in app-private prefs).
 * - Pairing codes are unwrapped from the Keystore-wrapped value in PairingStore
 *   and compared in constant time; failures feed a persisted PairingRateLimiter
 *   (lockout after 5 failures for 5 minutes). No pairing code => always refused.
 * - phone_get_tree / phone_screenshot run on the live PhoneAccessibilityService,
 *   which enforces ReadPolicy (paused / unknown foreground / sensitive guard)
 *   on the exact window it reads; this backend additionally refuses while paused
 *   or when that service is unavailable. Fail closed throughout.
 */
class AndroidBridgeBackend(ctx: Context) : BridgeBackend {
    private val appCtx: Context = ctx.applicationContext
    private val oauth = PersistentOAuthStore(appCtx)
    private val pairingLock = Any()
    private val window = PairingWindowController(PrefsWindowStore(appCtx))
    private val pairingCodes = AndroidPairingCodes.get(appCtx)

    // ---- OAuthPort delegation ----

    override fun registerClient(name: String?, redirectUris: List<String>, scope: String?, nowMs: Long): RegisterOutcome =
        oauth.registerClient(name, redirectUris, scope, nowMs)

    override fun createAuthorizationCode(
        clientId: String, redirectUri: String, scope: String, codeChallenge: String, nowMs: Long
    ): CreateCodeOutcome = oauth.createAuthorizationCode(clientId, redirectUri, scope, codeChallenge, nowMs)

    override fun exchangeAuthorizationCode(
        code: String, clientId: String?, redirectUri: String?, codeVerifier: String?,
        clientSecret: String?, nowMs: Long
    ): TokenOutcome = oauth.exchangeAuthorizationCode(code, clientId, redirectUri, codeVerifier, clientSecret, nowMs)

    override fun rotateRefreshToken(
        refreshToken: String, clientId: String?, clientSecret: String?, nowMs: Long
    ): TokenOutcome = oauth.rotateRefreshToken(refreshToken, clientId, clientSecret, nowMs)

    override fun validateAccessToken(token: String, nowMs: Long): AccessOutcome =
        oauth.validateAccessToken(token, nowMs)

    override fun revokeToken(token: String, clientId: String?, clientSecret: String?): Boolean =
        oauth.revokeToken(token, clientId, clientSecret)

    /** Revoke All also invalidates the pairing code, so a leaked code cannot register a new client afterwards. */
    override fun revokeAll() {
        oauth.revokeAll()
        synchronized(pairingLock) { clearPairing() }
        window.close()
    }

    override fun listClients(): List<ClientRecord> = oauth.listClients()

    override fun clientCount(): Int = oauth.clientCount()

    // ---- pairing gate ----

    override fun checkPairingCode(code: String, nowMs: Long): PairingCheck {
        synchronized(pairingLock) {
            val prefs = Prefs.prefs(appCtx)
            val limiter = PairingRateLimiter().apply {
                restore(
                    prefs.getInt(Prefs.KEY_PAIRING_FAILURES, 0),
                    prefs.getLong(Prefs.KEY_PAIRING_LOCKOUT_UNTIL, 0L)
                )
            }
            if (limiter.isLocked(nowMs)) {
                return PairingCheck.Locked(limiter.remainingLockoutMs(nowMs))
            }
            // One code source (PairingCodes, shared with the UI). Digit scripts and invisible direction
            // marks are normalized; the 10-minute life and single use are enforced by PairingSession.
            val expected = pairingCodes.current()
            if (expected == null) {
                // A stored but unreadable code is not a wrong guess; no stored code means used/expired/revoked.
                return if (prefs.contains(Prefs.KEY_PAIRING_WRAPPED)) PairingCheck.Unavailable else PairingCheck.Expired
            }
            val session = PairingSession(expected, prefs.getLong(Prefs.KEY_PAIRING_ISSUED_AT, 0L))
            return when (session.check(PairingDigits.normalize(code), nowMs)) {
                PairingSession.Result.OK -> {
                    // Single use: burn the code before anything else can happen.
                    clearPairing()
                    window.close() // one pairing per window
                    limiter.recordSuccess()
                    persistLimiter(limiter)
                    PairingCheck.Ok
                }
                PairingSession.Result.EXPIRED, PairingSession.Result.NONE -> PairingCheck.Expired
                PairingSession.Result.INVALID -> {
                    val nowLocked = limiter.recordFailure(nowMs)
                    persistLimiter(limiter)
                    if (nowLocked) PairingCheck.Locked(limiter.remainingLockoutMs(nowMs)) else PairingCheck.Invalid
                }
            }
        }
    }

    override fun isPairingWindowOpen(nowMs: Long): Boolean = window.isOpen(nowMs, isPaused())

    /**
     * Opens the 10-minute pairing window with a freshly rotated code (through the shared PairingCodes,
     * so the UI and the verifier see the same value). Returns the code, or null if it could not be stored.
     */
    @SuppressLint("ApplySharedPref") // commit(): the issue time must be durable before the UI shows the code
    fun openPairingWindow(nowMs: Long): String? {
        synchronized(pairingLock) {
            val code = pairingCodes.rotate() ?: return null
            Prefs.prefs(appCtx).edit().putLong(Prefs.KEY_PAIRING_ISSUED_AT, nowMs).commit()
            window.open(nowMs)
            return code
        }
    }

    fun closePairingWindow() = window.close()

    /** Deletes the active code. commit() so a process kill cannot resurrect a burned code. */
    @SuppressLint("ApplySharedPref")
    private fun clearPairing() {
        pairingCodes.invalidate()
        Prefs.prefs(appCtx).edit().remove(Prefs.KEY_PAIRING_ISSUED_AT).commit()
    }
    private fun persistLimiter(limiter: PairingRateLimiter) {
        Prefs.prefs(appCtx).edit()
            .putInt(Prefs.KEY_PAIRING_FAILURES, limiter.failuresSnapshot())
            .putLong(Prefs.KEY_PAIRING_LOCKOUT_UNTIL, limiter.lockoutUntilSnapshot())
            .apply()
    }
    // ---- tools ----

    override fun isPaused(): Boolean = Prefs.pauseOn(appCtx)

    override fun logOperation(tool: String, clientId: String, result: String) {
        // OperationLog stores only tool/client/result/timestamp — never screen content.
        OperationLog.append(appCtx, tool, clientId, result)
    }

    override fun callTool(name: String, arguments: JSONObject?): ToolOutcome = when (name) {
        "phone_status" -> ToolOutcome(false, phoneStatusJson(), "ok")
        "phone_get_tree" -> readTreeTool()
        "phone_screenshot" -> screenshotTool(arguments)
        "phone_list_apps" -> listAppsTool()
        else -> refuse("unknown_tool")
    }

    private fun phoneStatusJson(): String {
        val obj = JSONObject()
            .put("paused", isPaused())
            .put("guard_on", Prefs.guardOn(appCtx))
            .put("accessibility_enabled", PhoneAccessibilityService.instance != null)
            .put("bridge_running", LocalServer.running)
            .put("paired_clients", clientCount())
            .put("mcp_url", HttpRouter.MCP_URL)
            .put("bind", "127.0.0.1")
        return obj.toString()
    }

    private fun readTreeTool(): ToolOutcome {
        if (isPaused()) return refuse("paused")
        val service = PhoneAccessibilityService.instance ?: return refuse("accessibility_unavailable")
        // The service enforces ReadPolicy on the same root it serializes.
        return outcomeFromServiceJson(service.readTree())
    }

    private fun screenshotTool(arguments: JSONObject?): ToolOutcome {
        if (isPaused()) return refuse("paused")
        val service = PhoneAccessibilityService.instance ?: return refuse("accessibility_unavailable")
        val maxWidth = arguments?.optInt("maxWidth", 1080) ?: 1080
        if (maxWidth !in 1..4096) return refuse("invalid_width")
        val latch = CountDownLatch(1)
        var result: String? = null
        try {
            service.screenshot(maxWidth) { text ->
                result = text
                latch.countDown()
            }
        } catch (e: Exception) {
            return refuse("capture_failed")
        }
        val completed = try {
            latch.await(20, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!completed) return refuse("capture_timeout")
        val text = result ?: return refuse("capture_failed")
        // The service re-checks ReadPolicy before/after capture.
        return outcomeFromServiceJson(text)
    }

    private fun listAppsTool(): ToolOutcome {
        if (isPaused()) return refuse("paused")
        return try {
            val pm = appCtx.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            @Suppress("DEPRECATION")
            val resolved = pm.queryIntentActivities(intent, 0)
            val byPackage = LinkedHashMap<String, String>()
            for (info in resolved) {
                val activity = info.activityInfo ?: continue
                val pkg = activity.packageName ?: continue
                if (!byPackage.containsKey(pkg)) {
                    byPackage[pkg] = info.loadLabel(pm)?.toString()?.ifBlank { pkg } ?: pkg
                }
            }
            val sorted = byPackage.entries.sortedBy { it.value.lowercase() }
            val truncated = sorted.size > 500
            val apps = JSONArray()
            for ((pkg, label) in sorted.take(500)) {
                apps.put(JSONObject().put("package", pkg).put("label", label))
            }
            val body = JSONObject().put("apps", apps).put("truncated", truncated)
            ToolOutcome(false, body.toString(), "ok")
        } catch (e: Exception) {
            refuse("list_apps_failed")
        }
    }

    private fun outcomeFromServiceJson(text: String): ToolOutcome {
        return try {
            val obj = JSONObject(text)
            if (obj.optBoolean("refused", false)) {
                val reason = obj.optString("reason", "refused").ifBlank { "refused" }
                ToolOutcome(true, text, "refused:$reason")
            } else {
                ToolOutcome(false, text, "ok")
            }
        } catch (e: Exception) {
            refuse("read_failed")
        }
    }

    private fun refuse(reason: String): ToolOutcome =
        ToolOutcome(
            true,
            JSONObject().put("refused", true).put("reason", reason).toString(),
            "refused:$reason"
        )
}
