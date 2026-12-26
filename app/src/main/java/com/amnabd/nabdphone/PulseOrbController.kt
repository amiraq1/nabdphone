package com.amnabd.nabdphone

import android.accessibilityservice.AccessibilityService
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.amnabd.nabdphone.motion.Motion
import com.amnabd.nabdphone.motion.MotionPresets
import com.amnabd.nabdphone.motion.SpringValue
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Canvas-drawn fireball orb overlay (TYPE_ACCESSIBILITY_OVERLAY, non-focusable, touch-modal).
 *
 * Safety rules kept from the previous orb:
 * - It never intercepts keys/focus (FLAG_NOT_FOCUSABLE) and only receives touches inside its own
 *   small capsule (FLAG_NOT_TOUCH_MODAL); everything outside passes to the app underneath.
 * - It hides on sensitive/self apps, SystemUI, guard trigger, disabled prefs, pause revoke
 *   suppression and while a screenshot is being captured.
 * - Every entry point is fire-and-forget on the main looper and swallowed on failure, so a broken
 *   animation can never delay, reorder or block a control action or approval decision.
 */
internal class PulseOrbController(
    private val service: AccessibilityService,
    private val foregroundPackage: () -> String?
) : PulseOrbSink {
    private companion object {
        const val TAG = "PulseOrb"
        const val CONTROL_DISPLAY_MS = 1500L
        const val WAIT_TAIL_MS = 250L
        const val READ_DISPLAY_MS = 1500L
        const val CUTOUT_GAP_DP = 4f
        const val WATCHDOG_MS = 500L
        const val SCREENSHOT_SUPPRESS_TIMEOUT_MS = 8000L
        const val TOUCH_GUARD_MS = 450L
        const val SCREENSHOT_LATCH_MS = 160L
    }

    private val main = Handler(Looper.getMainLooper())
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var view: FireballOrbView? = null
    private var params: WindowManager.LayoutParams? = null
    private var visual: OrbVisualState = OrbVisualState.HIDDEN
    private var revoked = false
    private var activeTool: String? = null
    private var activeToolControl = false
    private var activeToolUntilMs = 0L
    private var expansion = OrbExpansion()
    private var pendingRequest: ApprovalRequest? = null
    private var touchGuardUntilMs = 0L
    private var screenshotSuppressedUntilMs = 0L
    private var lastApprovalSecond = -1
    private var lastA11yApprovalId: String? = null

    @Volatile
    var showing = false
        private set

    @Volatile
    private var destroyed = false

    private var tickerRunning = false
    private var lastFrameNs = 0L
    private var phaseMs = 0.0
    private var topOffsetPx = 0f
    private var screenW = 0
    private var screenH = 0
    private var targetW = 0f
    private var targetH = 0f
    private val widthSpring = SpringValue(0.0, MotionPresets.soft)
    private val heightSpring = SpringValue(0.0, MotionPresets.soft)

    private val interaction = object : OrbInteractionListener {
        override fun onOrbBodyTap() {
            val now = SystemClock.uptimeMillis()
            if (now < touchGuardUntilMs) return
            if (visual == OrbVisualState.APPROVAL) return
            expansion = toggleOrbExpansion(expansion, now)
            evaluate()
        }

        override fun onOrbBodyLongPress() {
            if (SystemClock.uptimeMillis() < touchGuardUntilMs) return
            openApp()
        }

        override fun onOrbPauseClick() {
            val now = SystemClock.uptimeMillis()
            if (now < touchGuardUntilMs) return
            togglePauseFromOrb()
        }

        override fun onOrbApproveClick() {
            decidePending(true)
        }

        override fun onOrbDenyClick() {
            decidePending(false)
        }
    }

    private val configCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            try {
                main.post {
                    try {
                        if (!destroyed) evaluate()
                    } catch (_: Exception) {
                        failAndHide()
                    }
                }
            } catch (_: Exception) {
                // Animation is best effort; configuration changes never affect control actions.
            }
        }

        override fun onLowMemory() {}
    }

    private val watchdog = object : Runnable {
        override fun run() {
            if (destroyed) return
            try {
                evaluate()
            } catch (_: Exception) {
                failAndHide()
            }
            if (!destroyed) {
                try {
                    main.postDelayed(this, WATCHDOG_MS)
                } catch (_: Exception) {
                    // ignore
                }
            }
        }
    }

    init {
        try {
            service.registerComponentCallbacks(configCallbacks)
        } catch (_: Exception) {
            // ignore: the orb still positions itself on every trigger
        }
        try {
            main.postDelayed(watchdog, WATCHDOG_MS)
        } catch (_: Exception) {
            // ignore
        }
    }

    // ---- PulseOrbSink (control actions, fire-and-forget) ----

    override fun onTap(x: Int, y: Int) {
        triggerControl("phone_click", -1L)
    }

    override fun onType(x: Int, y: Int) {
        triggerControl("phone_type", -1L)
    }

    override fun onScroll(direction: ScrollDirection, x: Int?, y: Int?) {
        triggerControl("phone_scroll", -1L)
    }

    override fun onOpenApp() {
        triggerControl("phone_open_app", -1L)
    }

    override fun onWait(ms: Long) {
        triggerControl("phone_wait", ms)
    }

    override fun onRead(tool: String) {
        triggerRead(tool)
    }

    private fun triggerControl(tool: String, waitMs: Long) {
        if (destroyed) return
        try {
            main.post {
                try {
                    if (!destroyed) onControlMain(tool, waitMs)
                } catch (_: Exception) {
                    failAndHide()
                }
            }
        } catch (_: Exception) {
            // Animation is best effort; the control action continues regardless.
        }
    }

    private fun onControlMain(tool: String, waitMs: Long) {
        revoked = false
        val now = SystemClock.uptimeMillis()
        // A control action dispatches its gesture right after this call: ignore capsule touches for a
        // short window so an injected tap near the top of the screen can never press Pause, Approve or
        // Deny (or trigger a long-press open).
        touchGuardUntilMs = now + TOUCH_GUARD_MS
        val reason = PulseOrbStateMachine.hideReason(safetyConditions())
        if (reason != null) {
            teardown(reason)
            return
        }
        activeTool = tool
        activeToolControl = true
        val baseMs = if (tool == "phone_wait" && waitMs > 0L) waitMs + WAIT_TAIL_MS else CONTROL_DISPLAY_MS
        activeToolUntilMs = now + baseMs
        evaluate()
    }

    private fun triggerRead(tool: String) {
        if (destroyed) return
        try {
            main.post {
                try {
                    if (!destroyed) onReadMain(tool)
                } catch (_: Exception) {
                    failAndHide()
                }
            }
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun onReadMain(tool: String) {
        val now = SystemClock.uptimeMillis()
        if (PulseOrbStateMachine.hideReason(safetyConditions()) != null) return
        if (revoked || now < screenshotSuppressedUntilMs) return
        if (safeBool { Prefs.pauseOn(service) } || !LocalServer.running) return
        activeTool = tool
        activeToolControl = false
        activeToolUntilMs = now + READ_DISPLAY_MS
        evaluate()
    }

    // ---- Public controller API used by the accessibility service ----

    /**
     * Persistent visibility entry point. Shows the orb when every visibility condition holds,
     * hides it when any fails, and respects revoke suppression unless [clearRevoke] is set.
     */
    fun showIfSafe(foregroundPkg: String? = null, clearRevoke: Boolean = false) {
        try {
            if (destroyed) return
            if (Looper.myLooper() == Looper.getMainLooper()) {
                refreshMain(foregroundPkg, clearRevoke)
            } else {
                main.post {
                    try {
                        if (!destroyed) refreshMain(foregroundPkg, clearRevoke)
                    } catch (_: Throwable) {
                        // ignore
                    }
                }
            }
        } catch (_: Throwable) {
            // ignore
        }
    }

    private fun refreshMain(foregroundPkg: String?, clearRevoke: Boolean) {
        if (destroyed) return
        if (clearRevoke) revoked = false
        evaluate(foregroundOverride = foregroundPkg)
    }

    fun hideImmediately(reason: OrbHideReason) {
        try {
            if (reason == OrbHideReason.REVOKE) revoked = true
            if (Looper.myLooper() == Looper.getMainLooper()) {
                teardown(reason)
            } else {
                main.post {
                    try {
                        teardown(reason)
                    } catch (_: Throwable) {
                        // ignore
                    }
                }
            }
        } catch (_: Throwable) {
            // ignore
        }
    }

    fun hideIfSafe(foregroundPkg: String?, guardTriggered: Boolean = false) {
        if (!showing) return
        val conditions = safetyConditions(foregroundPkg, guardTriggered)
        val reason = PulseOrbStateMachine.hideReason(conditions) ?: return
        hideImmediately(reason)
    }

    /**
     * Hides the overlay synchronously (bounded wait on the main thread) before takeScreenshot so the
     * character never appears in captured frames. A timeout in [evaluate] guarantees it comes back
     * even if the screenshot callback never arrives.
     */
    fun suppressForScreenshot() {
        try {
            if (destroyed) return
            val apply = {
                screenshotSuppressedUntilMs = SystemClock.uptimeMillis() + SCREENSHOT_SUPPRESS_TIMEOUT_MS
                evaluate()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                apply()
            } else {
                val latch = CountDownLatch(1)
                main.post {
                    try {
                        apply()
                    } finally {
                        latch.countDown()
                    }
                }
                try {
                    latch.await(SCREENSHOT_LATCH_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        } catch (_: Throwable) {
            // best effort: the screenshot still runs and WindowPolicy already allows our own overlay
        }
    }

    fun resumeAfterScreenshot() {
        try {
            val apply = {
                screenshotSuppressedUntilMs = 0L
                evaluate()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                apply()
            } else {
                main.post {
                    try {
                        apply()
                    } catch (_: Throwable) {
                        // ignore
                    }
                }
            }
        } catch (_: Throwable) {
            // ignore
        }
    }

    fun destroy() {
        destroyed = true
        try {
            service.unregisterComponentCallbacks(configCallbacks)
        } catch (_: Exception) {
            // ignore
        }
        try {
            main.removeCallbacks(watchdog)
        } catch (_: Exception) {
            // ignore
        }
        hideImmediately(OrbHideReason.DETACH)
    }

    // ---- State evaluation ----

    private fun evaluate(foregroundOverride: String? = null, guardTriggered: Boolean = false) {
        if (destroyed) return
        val now = SystemClock.uptimeMillis()
        val paused = safeBool { Prefs.pauseOn(service) }
        val conditions = safetyConditions(foregroundOverride, guardTriggered)
        val safetyReason = PulseOrbStateMachine.hideReason(conditions)
        val suppressed = now < screenshotSuppressedUntilMs
        val enabled = conditions.orbOn && safetyReason == null && !revoked && !suppressed

        if (activeTool != null && now >= activeToolUntilMs) {
            activeTool = null
            activeToolControl = false
        }
        expansion = orbExpansionAt(expansion, now)
        val pending = safePending()
        pendingRequest = pending

        val nextVisual = deriveOrbVisualState(
            OrbVisualInputs(
                orbEnabled = enabled,
                bridgeRunning = LocalServer.running,
                paused = paused,
                activeToolName = activeTool,
                isControlAction = activeToolControl,
                pendingApproval = pending != null,
                expandedByTap = expansion.expanded
            )
        )
        if (nextVisual == OrbVisualState.APPROVAL) {
            expansion = OrbExpansion(false, now)
        }
        if (nextVisual == OrbVisualState.HIDDEN) {
            visual = OrbVisualState.HIDDEN
            if (showing || view != null) {
                val reason = safetyReason
                    ?: if (suppressed) OrbHideReason.POLICY_REFUSAL else OrbHideReason.ACTION_COMPLETE
                teardown(reason)
            }
            return
        }

        visual = nextVisual
        val density = displayDensity()
        val (sw, sh) = displaySize()
        screenW = sw
        screenH = sh
        topOffsetPx = orbTopOffsetPx(cutoutBottomPx(), statusBarHeightPx(), CUTOUT_GAP_DP * density)
        val sizeDp = orbWindowSizeDp(visual, expansion.expanded, sw / density)
        val tw = (sizeDp.widthDp * density).coerceAtLeast(1f)
        val th = (sizeDp.heightDp * density).coerceAtLeast(1f)
        val reduced = isReducedNow()

        if (view == null || !showing) {
            targetW = tw
            targetH = th
            widthSpring.snap(tw.toDouble())
            heightSpring.snap(th.toDouble())
            val created = ensureView()
            if (created == null) {
                failAndHide()
                return
            }
            showing = true
        } else if (abs(targetW - tw) > 0.5f || abs(targetH - th) > 0.5f) {
            targetW = tw
            targetH = th
            if (reduced) {
                widthSpring.snap(tw.toDouble())
                heightSpring.snap(th.toDouble())
            } else {
                widthSpring.setTarget(tw.toDouble(), MotionPresets.soft)
                heightSpring.setTarget(th.toDouble(), MotionPresets.soft)
            }
        }

        val v = view ?: return
        configureView(v, now, reduced)
        if (reduced) {
            stopFrameLoop()
            widthSpring.snap(targetW.toDouble())
            heightSpring.snap(targetH.toDouble())
            applyLayout(force = true)
            v.invalidate()
        } else {
            startFrameLoop()
        }
    }

    private fun configureView(v: FireballOrbView, now: Long, reduced: Boolean) {
        val rtl = rtlNow()
        v.rtl = rtl
        v.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        v.reducedMotion = reduced
        v.visualState = visual
        v.expandedByTap = expansion.expanded
        v.phaseMs = phaseMs.toFloat()
        v.actionLabel = if (visual == OrbVisualState.ACTIVE_CONTROL) orbToolLabel(activeTool) else null
        val req = pendingRequest
        if (visual == OrbVisualState.APPROVAL && req != null) {
            v.approvalTitle = orbToolLabel(req.tool)
            v.approvalDetail = req.summary.ifBlank { req.clientName }
            val newRequest = req.requestId != lastA11yApprovalId
            lastA11yApprovalId = req.requestId
            updateApprovalOnView(v, forceA11y = newRequest)
        } else {
            v.approvalTitle = null
            v.approvalDetail = null
            v.approvalRemainingMs = 0L
            v.approvalFraction = 0f
            lastApprovalSecond = -1
            lastA11yApprovalId = null
        }
    }

    private fun updateApprovalOnView(v: FireballOrbView, forceA11y: Boolean = false) {
        val req = pendingRequest ?: return
        if (visual != OrbVisualState.APPROVAL) return
        val rem = orbApprovalRemainingMs(req.expiresAtMs, System.currentTimeMillis())
        v.approvalRemainingMs = rem
        v.approvalFraction = orbApprovalFraction(rem)
        val sec = ((rem + 999L) / 1000L).toInt()
        if (forceA11y || sec != lastApprovalSecond) {
            lastApprovalSecond = sec
            v.refreshAccessibility()
        }
    }

    // ---- Interactions from the capsule ----

    private fun openApp() {
        try {
            val intent = Intent(service, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            service.startActivity(intent)
        } catch (_: Exception) {
            // Some OEMs block background activity starts; the tap simply does nothing.
        }
    }

    private fun togglePauseFromOrb() {
        try {
            val prefs = Prefs.prefs(service)
            if (prefs.getBoolean(Prefs.KEY_PAUSE, false)) {
                prefs.edit().putBoolean(Prefs.KEY_PAUSE, false).apply()
                ContextCompat.startForegroundService(service, Intent(service, BridgeService::class.java))
            } else {
                ApprovalGate.queue.cancelAll()
                val pauseIntent = Intent(service, BridgeService::class.java).setAction(BridgeService.ACTION_PAUSE)
                ContextCompat.startForegroundService(service, pauseIntent)
            }
        } catch (_: Exception) {
            // ignore: the preference/notification route still works
        }
        expansion = OrbExpansion(false, SystemClock.uptimeMillis())
        evaluate()
    }

    private fun decidePending(approve: Boolean) {
        // Never decide from a cached request: re-read the queue now so a request that was never
        // displayed (safePending fallback) or a stale cache cannot be approved/denied.
        val displayedId = if (visual == OrbVisualState.APPROVAL) pendingRequest?.requestId else null
        val current = safePending()
        val allowed = orbApprovalDecisionAllowed(
            displayedId,
            current?.requestId,
            current?.expiresAtMs,
            System.currentTimeMillis(),
            SystemClock.uptimeMillis(),
            touchGuardUntilMs
        )
        if (!allowed || current == null) {
            // Refuse, then re-sync: nothing is decided and no notification is cancelled.
            evaluate()
            return
        }
        var decided = false
        try {
            decided = ApprovalGate.queue.decide(current.requestId, approve)
        } catch (_: Exception) {
            decided = false
        }
        if (decided) {
            try {
                ApprovalGate.cancelNotification(service, current.requestId)
            } catch (_: Exception) {
                // ignore: the decision itself already landed
            }
        }
        expansion = OrbExpansion(false, SystemClock.uptimeMillis())
        evaluate()
    }

    // ---- Window management ----

    private fun ensureView(): FireballOrbView? {
        view?.let { return it }
        return try {
            val v = FireballOrbView(service)
            v.listener = interaction
            val lp = WindowManager.LayoutParams(
                targetW.roundToInt().coerceAtLeast(1),
                targetH.roundToInt().coerceAtLeast(1),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            wm.addView(v, lp)
            view = v
            params = lp
            applyLayout(force = true)
            v
        } catch (e: Exception) {
            Log.w(TAG, "addView failed: ${e.javaClass.simpleName}")
            removeViewOnly()
            null
        }
    }

    private fun applyLayout(force: Boolean = false) {
        val v = view ?: return
        val p = params ?: return
        val sw = if (screenW > 0) screenW else displaySize().first
        val rtl = rtlNow()
        val w = widthSpring.value.toFloat().coerceAtLeast(1f)
        val h = heightSpring.value.toFloat().coerceAtLeast(1f)
        val left = (sw - w) / 2f
        val x = PulseOrbStateMachine.layoutOffsetX(left, w, sw, rtl)
        val iw = w.roundToInt().coerceAtLeast(1)
        val ih = h.roundToInt().coerceAtLeast(1)
        val y = topOffsetPx.roundToInt()
        if (force || iw != p.width || ih != p.height || x != p.x || y != p.y) {
            p.width = iw
            p.height = ih
            p.x = x
            p.y = y
            try {
                wm.updateViewLayout(v, p)
            } catch (_: Exception) {
                failAndHide()
            }
        }
    }

    private fun teardown(reason: OrbHideReason) {
        if (reason == OrbHideReason.REVOKE) revoked = true
        showing = false
        stopFrameLoop()
        visual = OrbVisualState.HIDDEN
        val v = view
        view = null
        params = null
        if (v != null) {
            v.listener = null
            try {
                wm.removeView(v)
            } catch (e: Exception) {
                Log.w(TAG, "removeView failed: ${e.javaClass.simpleName}")
            }
        }
        expansion = OrbExpansion(false, SystemClock.uptimeMillis())
        activeTool = null
        activeToolControl = false
        pendingRequest = null
        lastApprovalSecond = -1
    }

    private fun removeViewOnly() {
        val v = view
        view = null
        params = null
        if (v != null) {
            try {
                wm.removeView(v)
            } catch (_: Exception) {
                // ignore
            }
        }
    }

    private fun failAndHide() {
        try {
            teardown(OrbHideReason.ANIMATION_FAILED)
        } catch (_: Throwable) {
            removeViewOnly()
            showing = false
        }
    }

    // ---- 120 Hz frame loop ----

    private fun startFrameLoop() {
        if (tickerRunning) return
        tickerRunning = true
        lastFrameNs = 0L
        try {
            Choreographer.getInstance().postFrameCallback(frameCallback)
        } catch (_: Exception) {
            tickerRunning = false
            failAndHide()
        }
    }

    private fun stopFrameLoop() {
        if (!tickerRunning) return
        tickerRunning = false
        try {
            Choreographer.getInstance().removeFrameCallback(frameCallback)
        } catch (_: Exception) {
            // ignore
        }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!tickerRunning) return
            try {
                val v = view
                if (v == null) {
                    tickerRunning = false
                    return
                }
                val now = SystemClock.uptimeMillis()
                val scale = currentAnimatorScale()
                if (PulseOrbStateMachine.reducedMotionFor(scale) || safeReducedMotion()) {
                    tickerRunning = false
                    v.reducedMotion = true
                    widthSpring.snap(targetW.toDouble())
                    heightSpring.snap(targetH.toDouble())
                    applyLayout(force = true)
                    v.invalidate()
                    return
                }
                val dtMs = if (lastFrameNs == 0L) {
                    16.0
                } else {
                    ((frameTimeNanos - lastFrameNs) / 1_000_000.0).coerceIn(1.0, 50.0)
                }
                lastFrameNs = frameTimeNanos
                val visualDt = (dtMs / scale).coerceIn(0.0, 50.0)
                phaseMs = (phaseMs + visualDt) % 60_000.0
                val dtSeconds = (visualDt / 1000.0).coerceIn(0.0, 0.05)
                widthSpring.step(dtSeconds)
                heightSpring.step(dtSeconds)

                v.phaseMs = phaseMs.toFloat()
                v.reducedMotion = false
                updateApprovalOnView(v)
                applyLayout()
                v.invalidate()

                // Cheap time-based transitions checked per frame for crisp timing.
                if (expansion.expanded && now - expansion.toggledAtMs >= ORB_AUTO_COLLAPSE_MS) {
                    expansion = OrbExpansion(false, now)
                    evaluate()
                } else if (activeTool != null && now >= activeToolUntilMs) {
                    activeTool = null
                    activeToolControl = false
                    evaluate()
                } else if (pendingRequest != null && System.currentTimeMillis() >= pendingRequest!!.expiresAtMs) {
                    evaluate()
                }
                if (!tickerRunning) return
                Choreographer.getInstance().postFrameCallback(this)
            } catch (_: Exception) {
                failAndHide()
            }
        }
    }

    // ---- Helpers ----

    private fun safetyConditions(foregroundOverride: String? = null, guardTriggered: Boolean = false): OrbConditions {
        val controlEnabled = safeBool { Prefs.controlEnabled(service) }
        val orbOn = safeBool { Prefs.pulseOrbOn(service) }
        return OrbConditions(
            // Pause is rendered as the PAUSED ember state, not as a hide reason.
            paused = false,
            controlEnabled = controlEnabled,
            orbOn = orbOn,
            foregroundPackage = foregroundOverride ?: safeForeground(),
            extraSensitive = safeExtras(),
            guardTriggered = guardTriggered,
            detached = destroyed
        )
    }

    private fun safePending(): ApprovalRequest? = try {
        ApprovalGate.queue.pending().firstOrNull()
    } catch (_: Exception) {
        null
    }

    private fun orbToolLabel(tool: String?): String {
        val name = tool.orEmpty().trim().lowercase(Locale.ROOT)
        return when (LogPresenter.toolOf(name)) {
            LogPresenter.Tool.STATUS -> service.getString(R.string.log_tool_status)
            LogPresenter.Tool.GET_TREE -> service.getString(R.string.log_tool_get_tree)
            LogPresenter.Tool.SCREENSHOT -> service.getString(R.string.log_tool_screenshot)
            LogPresenter.Tool.LIST_APPS -> service.getString(R.string.log_tool_list_apps)
            LogPresenter.Tool.LIST_COMMANDS -> service.getString(R.string.log_tool_list_commands)
            LogPresenter.Tool.GET_NOTIFICATIONS -> service.getString(R.string.log_tool_get_notifications)
            LogPresenter.Tool.CLICK -> service.getString(R.string.log_tool_click)
            LogPresenter.Tool.TYPE -> service.getString(R.string.log_tool_type)
            LogPresenter.Tool.SCROLL -> service.getString(R.string.log_tool_scroll)
            LogPresenter.Tool.GLOBAL_ACTION -> service.getString(R.string.log_tool_global_action)
            LogPresenter.Tool.OPEN_APP -> service.getString(R.string.log_tool_open_app)
            LogPresenter.Tool.OPEN_URL -> service.getString(R.string.log_tool_open_url)
            LogPresenter.Tool.WAIT -> service.getString(R.string.log_tool_wait)
            LogPresenter.Tool.RUN_COMMAND -> service.getString(R.string.log_tool_run_command)
            LogPresenter.Tool.PREVIEW_COMMAND -> service.getString(R.string.log_tool_preview_command)
            LogPresenter.Tool.REPLY_NOTIFICATION -> service.getString(R.string.log_tool_reply_notification)
            LogPresenter.Tool.OAUTH_REGISTER -> service.getString(R.string.log_tool_oauth_register)
            LogPresenter.Tool.OAUTH_AUTHORIZE -> service.getString(R.string.log_tool_oauth_authorize)
            LogPresenter.Tool.OAUTH_TOKEN -> service.getString(R.string.log_tool_oauth_token)
            LogPresenter.Tool.UNKNOWN -> service.getString(R.string.log_tool_unknown)
        }
    }

    @Suppress("DEPRECATION")
    private fun displaySize(): Pair<Int, Int> = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val point = Point()
            wm.defaultDisplay.getRealSize(point)
            point.x to point.y
        }
    } catch (_: Exception) {
        val dm = service.resources.displayMetrics
        dm.widthPixels to dm.heightPixels
    }

    private fun displayDensity(): Float {
        val density = service.resources.displayMetrics.density
        return if (density > 0f && !density.isNaN()) density else 1f
    }

    private fun cutoutBottomPx(): Int = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val cutout = wm.currentWindowMetrics.windowInsets.displayCutout
            val rectBottom = cutout?.boundingRects?.maxOfOrNull { it.bottom } ?: 0
            val safeTop = cutout?.safeInsetTop ?: 0
            maxOf(rectBottom, safeTop)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cutout = wm.defaultDisplay.cutout
            val rectBottom = cutout?.boundingRects?.maxOfOrNull { it.bottom } ?: 0
            val safeTop = cutout?.safeInsetTop ?: 0
            maxOf(rectBottom, safeTop)
        } else {
            0
        }
    } catch (_: Exception) {
        0
    }

    private fun statusBarHeightPx(): Int = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.windowInsets.getInsets(android.view.WindowInsets.Type.statusBars()).top
        } else {
            (24f * displayDensity()).roundToInt()
        }
    } catch (_: Exception) {
        (24f * displayDensity()).roundToInt()
    }

    private fun rtlNow(): Boolean = try {
        service.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
    } catch (_: Exception) {
        true
    }

    private fun safeForeground(): String? = try {
        foregroundPackage()
    } catch (_: Exception) {
        null
    }

    private fun safeExtras(): List<String> = try {
        Prefs.extraSensitive(service)
    } catch (_: Exception) {
        emptyList()
    }

    private fun safeBool(block: () -> Boolean): Boolean = try {
        block()
    } catch (_: Exception) {
        false
    }

    private fun currentAnimatorScale(): Float = try {
        Settings.Global.getFloat(service.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    } catch (_: Exception) {
        1f
    }

    private fun isReducedNow(): Boolean = try {
        Motion.reducedMotion(service) || PulseOrbStateMachine.reducedMotionFor(currentAnimatorScale())
    } catch (_: Exception) {
        false
    }

    private fun safeReducedMotion(): Boolean = try {
        Motion.reducedMotion(service)
    } catch (_: Exception) {
        false
    }
}
