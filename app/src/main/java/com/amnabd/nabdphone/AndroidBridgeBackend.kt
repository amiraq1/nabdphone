package com.amnabd.nabdphone

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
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

    override fun revokeAll() = oauth.revokeAll()

    override fun listClients(): List<ClientRecord> = oauth.listClients()

    override fun clientCount(): Int = oauth.clientCount()

    // ---- pairing gate ----

    override fun checkPairingCode(code: String, nowMs: Long): PairingCheck {
        val wrapped = Prefs.prefs(appCtx).getString(Prefs.KEY_PAIRING_WRAPPED, null)
            ?: return PairingCheck.Invalid
        val expected = PairingStore.unwrap(appCtx, wrapped) ?: return PairingCheck.Invalid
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
            val candidate = code.trim()
            val matches = candidate.length == expected.length && MessageDigest.isEqual(
                candidate.toByteArray(Charsets.UTF_8),
                expected.toByteArray(Charsets.UTF_8)
            )
            if (matches) {
                limiter.recordSuccess()
                persistLimiter(limiter)
                return PairingCheck.Ok
            }
            val nowLocked = limiter.recordFailure(nowMs)
            persistLimiter(limiter)
            return if (nowLocked) {
                PairingCheck.Locked(limiter.remainingLockoutMs(nowMs))
            } else {
                PairingCheck.Invalid
            }
        }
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
