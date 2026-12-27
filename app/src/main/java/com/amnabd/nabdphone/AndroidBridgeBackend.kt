package com.amnabd.nabdphone

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import com.amnabd.nabdphone.commands.CommandExecutor
import com.amnabd.nabdphone.commands.CommandPreview
import com.amnabd.nabdphone.commands.CommandStore
import com.amnabd.nabdphone.commands.PreviewDriver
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

    override fun revokeToken(token: String, clientId: String?, clientSecret: String?): Boolean {
        val revoked = oauth.revokeToken(token, clientId, clientSecret)
        if (revoked) {
            OneTaskAllow.get(appCtx).onClientAccessRevoked()
            PhoneAccessibilityService.instance?.hidePulseOrbForRevoke()
        }
        return revoked
    }

    /** Revoke All also invalidates the pairing code, so a leaked code cannot register a new client afterwards. */
    override fun revokeAll() {
        oauth.revokeAll()
        synchronized(pairingLock) { clearPairing() }
        window.close()
        // Pending approvals and any temporary one-task allow die with the access they were asked for.
        OneTaskAllow.get(appCtx).onClientAccessRevoked()
        TimedControlGate.forceDisable(appCtx)
        InteractiveSnapshotStore.global.clear()
        PhoneAccessibilityService.instance?.hidePulseOrbForRevoke()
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

    override fun callTool(name: String, arguments: JSONObject?, call: CallContext): ToolOutcome = when (name) {
        in ControlTools.NAMES -> controlTool(name, arguments, call)
        "phone_run_command" -> runCommand(arguments, call)
        "phone_reply_notification" -> replyNotification(arguments, call)
        "phone_list_commands" -> listCommands()
        "phone_get_notifications" -> getNotifications()
        "phone_preview_command" -> previewCommand(arguments, call)
        else -> callTool(name, arguments)
    }

    /** Defence in depth: McpProtocol already checked the scope; the policy checks it again against the live screen. */
    private fun controlEnv(service: PhoneAccessibilityService, tool: String, call: CallContext) = ControlEnv(
        driver = service.controlDriver(tool),
        policy = { service.controlRefusal(call.scopes) },
        extraSensitive = Prefs.extraSensitive(appCtx),
        approve = { _, _, _ -> null },
        strictness = { ApprovalStrictness.SAFE_AUTO },
        policyDetail = { service.controlRefusalWithDetail(call.scopes) },
        oneTaskAllow = OneTaskAllow.get(appCtx),
        touchGuard = service.touchGuard,
        allowedPackages = Prefs.controlAllowlist(appCtx),
        snapshotStore = InteractiveSnapshotStore.global
    )

    private fun controlDisabledOrUserTouch(): ToolOutcome =
        if (PhoneAccessibilityService.instance?.touchGuard?.isHalted() == true) {
            ControlTools.refuse(TouchStopGuard.REASON_USER_TOUCH)
        } else {
            ControlTools.refuse("control_disabled")
        }

    private fun controlTool(name: String, arguments: JSONObject?, call: CallContext): ToolOutcome {
        // Cheap refusals first so a disabled bridge never touches the screen.
        if (isPaused()) return ControlTools.refuse("paused")
        TimedControlGate.checkAndExpire(appCtx)
        if ((appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isKeyguardLocked == true) {
            TimedControlGate.disableForScreenLock(appCtx)
            return ControlTools.refuse("screen_locked")
        }
        if (!Prefs.controlEnabled(appCtx)) return controlDisabledOrUserTouch()
        if (Prefs.netMode(appCtx) == NetMode.FUNNEL && !Prefs.allowControlInFunnel(appCtx)) {
            return ControlTools.refuse("funnel_control_disabled")
        }
        val service = PhoneAccessibilityService.instance ?: return ControlTools.refuse("accessibility_unavailable")
        return ControlTools.run(name, arguments, controlEnv(service, name, call))
    }

    private fun listCommands(): ToolOutcome {
        if (isPaused()) return refuse("paused")
        val pm = appCtx.packageManager
        val arr = JSONArray()
        for (map in CommandStore.maps(appCtx)) {
            val installed = try { pm.getPackageInfo(map.packageName, 0).longVersionCode } catch (_: Exception) { null }
            for (op in map.operations) {
                arr.put(
                    JSONObject().put("package_name", map.packageName).put("id", op.id)
                        .put("description_ar", op.descriptionAr).put("type", op.type.name)
                        .put("requires_approval", op.requiresApproval).put("params", JSONArray(op.params))
                        .put("compatible", !map.versionMismatch(installed))
                )
            }
        }
        return ToolOutcome(false, JSONObject().put("commands", arr).toString(), "ok")
    }

    private fun runCommand(arguments: JSONObject?, call: CallContext): ToolOutcome {
        if (isPaused()) return ControlTools.refuse("paused")
        TimedControlGate.checkAndExpire(appCtx)
        if ((appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isKeyguardLocked == true) {
            TimedControlGate.disableForScreenLock(appCtx)
            return ControlTools.refuse("screen_locked")
        }
        if (!Prefs.controlEnabled(appCtx)) return controlDisabledOrUserTouch()
        if (Prefs.netMode(appCtx) == NetMode.FUNNEL && !Prefs.allowControlInFunnel(appCtx)) {
            return ControlTools.refuse("funnel_control_disabled")
        }
        val service = PhoneAccessibilityService.instance ?: return ControlTools.refuse("accessibility_unavailable")
        val pkg = arguments?.optString("package_name", "").orEmpty()
        val id = arguments?.optString("id", "").orEmpty()
        val map = CommandStore.maps(appCtx).firstOrNull { it.packageName == pkg } ?: return ControlTools.refuse("unknown_command")
        val params = HashMap<String, String>()
        val given = arguments?.optJSONObject("params")
        if (given != null) for (k in given.keys()) params[k] = given.opt(k) as? String ?: return ControlTools.refuse("invalid_params")
        val env = controlEnv(service, "phone_run_command", call)
        val executor = CommandExecutor(
            env.driver, env.policy, env.extraSensitive,
            approve = { null },
            strictness = { ApprovalStrictness.SAFE_AUTO },
            clock = System::currentTimeMillis,
            touchGuard = service.touchGuard
        )
        val r = executor.run(map, id, params)
        val body = JSONObject().put("ok", r.ok).put("status", r.status).put("steps_completed", r.stepsCompleted)
            .put("total_steps", r.totalSteps).put("command", r.commandId)
        r.stoppedAtStep?.let { body.put("stopped_at_step", it) }
        // The log line carries the command, its type, the step count and the result, never parameters.
        return ToolOutcome(!r.ok, body.toString(), r.logResult())
    }

    /**
     * Dry run of a registered command: evaluates it against the current screen but never executes it.
     * Read-only: the control switch does not gate it, only the pause does. The orb shows READING via
     * notifyOrbRead (never the control indicator/driver). Refusals are fail-closed.
     */
    private fun isDeviceLocked(): Boolean =
        (appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isKeyguardLocked == true

    private fun previewCommand(arguments: JSONObject?, call: CallContext): ToolOutcome {
        if (Scope.READ !in call.scopes) return ControlTools.refuse("insufficient_scope")
        if (isPaused()) return ControlTools.refuse("paused")
        if (isDeviceLocked()) return ControlTools.refuse("screen_locked")
        val service = PhoneAccessibilityService.instance ?: return ControlTools.refuse("accessibility_unavailable")
        // Exact argument shape and param parsing as runCommand: non-string values are invalid_params.
        val pkg = arguments?.optString("package_name", "").orEmpty()
        val id = arguments?.optString("id", "").orEmpty()
        val params = HashMap<String, String>()
        val given = arguments?.optJSONObject("params")
        if (given != null) for (k in given.keys()) params[k] = given.opt(k) as? String ?: return ControlTools.refuse("invalid_params")
        val map = CommandStore.maps(appCtx).firstOrNull { it.packageName == pkg } ?: return ControlTools.refuse("unknown_command")
        // Preview-only adapter: reads the tree and the installed version through the same internal driver,
        // but never calls an action and never builds a control driver with the orb/indicator, so the
        // preview cannot act and does not touch control state.
        val driver = object : PreviewDriver {
            private val control = AndroidControlDriver(service)
            override fun snapshot() = control.snapshot()
            override fun installedVersionCode(packageName: String) = control.installedVersionCode(packageName)
        }
        val result = CommandPreview(
            driver, Prefs.extraSensitive(appCtx), Prefs.guardOn(appCtx), isPaused(), OneTaskAllow.get(appCtx)
        ).preview(map, id, params)
        try { service.notifyOrbRead("phone_preview_command") } catch (_: Exception) {}
        return ToolOutcome(!result.ok, result.toJson().toString(), result.logResult())
    }

    private fun getNotifications(): ToolOutcome {
        try { PhoneAccessibilityService.instance?.notifyOrbRead("phone_get_notifications") } catch (_: Exception) {}
        notificationReadRefusal(isPaused(), isDeviceLocked(), NotificationBridgeService.instance != null)?.let {
            return refuse(it)
        }
        val svc = NotificationBridgeService.instance ?: return refuse("notification_bridge_disabled")
        val views = NotificationFilter.filter(svc.models(), Prefs.extraSensitive(appCtx))
        val arr = JSONArray()
        for (v in views) {
            arr.put(
                JSONObject().put("key", v.key).put("package_name", v.packageName).put("title", v.title)
                    .put("text", v.text).put("redacted", v.redacted).put("can_reply", v.canReply).put("posted_at", v.postTimeMs)
            )
        }
        // logResult is a fixed word: notification text is never logged.
        return ToolOutcome(false, JSONObject().put("notifications", arr).toString(), "ok")
    }

    private fun replyNotification(arguments: JSONObject?, call: CallContext): ToolOutcome {
        if (Scope.CONTROL !in call.scopes) return ControlTools.refuse("insufficient_scope")
        if (isPaused()) return ControlTools.refuse("paused")
        if (isDeviceLocked()) {
            TimedControlGate.disableForScreenLock(appCtx)
            return ControlTools.refuse("screen_locked")
        }
        val key = arguments?.optString("key", "").orEmpty()
        val text = arguments?.optString("text", "")
        if (key.isEmpty() || key.length > 256) return ControlTools.refuse("invalid_arguments")
        val svc = NotificationBridgeService.instance ?: return ControlTools.refuse("notification_bridge_disabled")
        val guard = PhoneAccessibilityService.instance?.touchGuard
            ?: return ControlTools.refuse("accessibility_unavailable")
        return executeNotificationReply(
            isPaused = { isPaused() },
            isScreenLocked = {
                val locked = isDeviceLocked()
                if (locked) TimedControlGate.disableForScreenLock(appCtx)
                locked
            },
            controlEnabled = {
                TimedControlGate.checkAndExpire(appCtx)
                Prefs.controlEnabled(appCtx)
            },
            touchGuard = guard,
            validate = {
                val extras = Prefs.extraSensitive(appCtx)
                val target = svc.models().firstOrNull { it.key == key } ?: return@executeNotificationReply "notification_not_found"
                NotificationFilter.replyRefusal(
                    target.packageName, target.canReply, text, extras,
                    replyAllowlist = Prefs.replyAllowlist(appCtx)
                )
            },
            sendReply = { svc.reply(key, text.orEmpty()) }
        )
    }

    internal companion object {
        internal fun notificationReadRefusal(
            paused: Boolean,
            screenLocked: Boolean,
            bridgeAvailable: Boolean
        ): String? = when {
            paused -> "paused"
            screenLocked -> "screen_locked"
            !bridgeAvailable -> "notification_bridge_disabled"
            else -> null
        }

        /**
         * Captures [touchGuard]'s stopEpoch at entry, holds control active across validation,
         * and re-checks pause, screen lock, controlEnabled, and stopEpoch immediately before sending the reply.
         */
        internal fun executeNotificationReply(
            isPaused: () -> Boolean,
            isScreenLocked: () -> Boolean = { false },
            controlEnabled: () -> Boolean,
            touchGuard: TouchStopGuard?,
            validate: () -> String?,
            sendReply: () -> String?
        ): ToolOutcome {
            val entryEpoch = touchGuard?.currentStopEpoch()
            touchGuard?.beginControl()
            try {
                if (isPaused()) return ControlTools.refuse("paused")
                if (isScreenLocked()) return ControlTools.refuse("screen_locked")
                touchGuard?.checkRefusal(entryEpoch)?.let { return ControlTools.refuse(it) }
                if (!controlEnabled()) return ControlTools.refuse("control_disabled")
                validate()?.let { return ControlTools.refuse(it) }
                if (isPaused()) return ControlTools.refuse("paused")
                if (isScreenLocked()) return ControlTools.refuse("screen_locked")
                touchGuard?.checkRefusal(entryEpoch)?.let { return ControlTools.refuse(it) }
                if (!controlEnabled()) return ControlTools.refuse("control_disabled")
                sendReply()?.let { return ControlTools.refuse(it) }
                return ToolOutcome(false, JSONObject().put("ok", true).toString(), "ok")
            } finally {
                touchGuard?.endControl()
            }
        }
    }

    override fun callTool(name: String, arguments: JSONObject?): ToolOutcome = when (name) {
        "phone_status" -> ToolOutcome(false, phoneStatusJson(), "ok")
        "phone_get_tree" -> readTreeTool(arguments)
        "phone_screenshot" -> screenshotTool(arguments)
        "phone_list_apps" -> listAppsTool()
        else -> refuse("unknown_tool")
    }

    private fun phoneStatusJson(): String {
        TimedControlGate.checkAndExpire(appCtx)
        val service = PhoneAccessibilityService.instance
        val locked = (appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isKeyguardLocked == true
        val fgPkg = service?.foregroundPackage()
        val fgState = when {
            service == null -> "unavailable"
            locked -> "locked"
            fgPkg.isNullOrBlank() -> "unknown"
            ReadPolicy.isSelf(fgPkg) -> "self_app"
            fgPkg == WindowPolicy.SYSTEM_UI_PACKAGE -> "system_ui"
            SensitiveApps.isSensitive(fgPkg, Prefs.extraSensitive(appCtx)) -> "sensitive"
            else -> "ready"
        }
        val controlEnabled = Prefs.controlEnabled(appCtx)
        val remainingMs = TimedControlGate.timer.remainingMs()
        val controlMode = when {
            !controlEnabled -> "off"
            TimedControlGate.timer.isActive() -> "timed"
            else -> "manual"
        }
        val obj = JSONObject()
            .put("paused", isPaused())
            .put("guard_on", Prefs.guardOn(appCtx))
            .put("accessibility_enabled", service != null)
            .put("bridge_running", LocalServer.running)
            .put("paired_clients", clientCount())
            .put("mcp_url", HttpRouter.MCP_URL)
            .put("bind", "127.0.0.1")
            .put("foreground_state", fgState)
            .put("foreground_package", fgPkg ?: JSONObject.NULL)
            .put("control_enabled", controlEnabled)
            .put("control_mode", controlMode)
            .put("control_remaining_ms", remainingMs ?: JSONObject.NULL)
            .put("net_mode", Prefs.netMode(appCtx).name.lowercase())
            .put("allow_control_in_funnel", Prefs.allowControlInFunnel(appCtx))
        return obj.toString()
    }

    private fun readTreeTool(arguments: JSONObject?): ToolOutcome {
        try { PhoneAccessibilityService.instance?.notifyOrbRead("phone_get_tree") } catch (_: Exception) {}
        if (isPaused()) return refuse("paused")
        if (isDeviceLocked()) return refuse("screen_locked")
        val mode = arguments?.optString("mode", "full")?.lowercase() ?: "full"
        if (mode != "full" && mode != "interactive") return refuse("invalid_arguments")
        val service = PhoneAccessibilityService.instance ?: return refuse("accessibility_unavailable")
        // The service enforces ReadPolicy on the same root it serializes.
        return outcomeFromServiceJson(service.readTree(mode))
    }

    private fun screenshotTool(arguments: JSONObject?): ToolOutcome {
        if (isPaused()) return refuse("paused")
        if (isDeviceLocked()) return refuse("screen_locked")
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
        return ToolsDispatcher.screenshotOutcome(text)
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
                val detail = obj.optString("detail", "").ifBlank { null }
                val log = if (detail != null) "refused:$reason($detail)" else "refused:$reason"
                ToolOutcome(true, text, log)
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
            ToolsDispatcher.refusalText(reason),
            "refused:$reason"
        )
}
