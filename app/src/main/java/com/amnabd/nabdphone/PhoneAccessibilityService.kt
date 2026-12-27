package com.amnabd.nabdphone

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream

/** Local read-only service. No networking or control actions are exposed. */
class PhoneAccessibilityService : AccessibilityService() {
    companion object {
        /** Live instance for the on-device bridge backend; null while the service is off (fail closed). */
        @Volatile
        var instance: PhoneAccessibilityService? = null
            private set
    }

    private val windowRevision = WindowRevision()
    private val windowTracker = WindowChangeTracker()
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val touchOverlay by lazy {
        TouchWatchOverlay(this) { rawX, rawY, eventTimeMs, deviceId ->
            onOverlayOutsideTouch(rawX, rawY, eventTimeMs, deviceId)
        }
    }
    @Volatile private var gestureDispatchActive = false
    @Volatile private var syntheticTouchMatched = false
    @Volatile private var activeGestureLatch: java.util.concurrent.CountDownLatch? = null
    @Volatile private var activeGestureCancelled = false

    internal val touchGuard = TouchStopGuard(
        isMonitoringAvailable = { touchOverlay.isAttached() },
        onCancelGesture = { cancelActiveGesture() },
        approvalQueue = null,
        onStopLogged = { reason ->
            try { OperationLog.append(this, "touch_guard", "system", "stop:$reason") } catch (_: Exception) {}
        }
    )
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        windowRevision.onPreferenceChanged(key)
        onPreferenceChanged(key)
    }
    @Volatile
    private var orbController: PulseOrbController? = null
    private fun orb(): PulseOrbController {
        orbController?.let { return it }
        return synchronized(this) {
            orbController ?: PulseOrbController(this) { orbForegroundPackage() }.also { orbController = it }
        }
    }
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Prefs.prefs(this).registerOnSharedPreferenceChangeListener(settingsListener)
        val attached = touchOverlay.attach()
        if (isDebuggable()) android.util.Log.d("NabdTouchDiag", "touchOverlay.attach=$attached")
        windowTracker.seed(
            currentForegroundPackage(),
            windowModels(),
            resources.configuration.orientation,
            currentRotation()
        )
        orb().showIfSafe()
    }
    override fun onDestroy() {
        touchOverlay.detach()
        orbController?.destroy()
        orbController = null
        if (instance === this) instance = null
        OneTaskAllow.get(this).revoke("accessibility_stopped")
        windowRevision.bump()
        Prefs.prefs(this).unregisterOnSharedPreferenceChangeListener(settingsListener)
        super.onDestroy()
    }
    override fun onUnbind(intent: Intent?): Boolean {
        touchOverlay.detach()
        orbController?.destroy()
        orbController = null
        return super.onUnbind(intent)
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val type = event?.eventType ?: return
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            val fgPkg = currentForegroundPackage()
            val models = windowModels()
            val effect = windowTracker.onAccessibilityEvent(type, event.packageName?.toString(), fgPkg, models)
            if (effect.bumpRevision) windowRevision.bump()
            orbController?.showIfSafe(orbForegroundPackage())
            val allow = OneTaskAllow.get(this)
            if (allow.current() != null) allow.onForegroundChanged(fgPkg)
        }
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val effect = windowTracker.onConfigurationChanged(newConfig.orientation, currentRotation())
        if (effect.bumpRevision) windowRevision.bump()
        orbController?.showIfSafe(orbForegroundPackage())
    }
    override fun onInterrupt() {
        windowRevision.bump()
        orbController?.hideImmediately(OrbHideReason.DETACH)
    }

    private fun onPreferenceChanged(key: String?) {
        TouchStopGuard.applyPreferenceChange(
            key = key,
            paused = Prefs.pauseOn(this),
            controlEnabled = Prefs.controlEnabled(this),
            guard = touchGuard
        )
        val orb = orbController ?: return
        when (key) {
            Prefs.KEY_GUARD ->
                if (Prefs.guardOn(this)) orb.hideImmediately(OrbHideReason.GUARD_TRIGGER)
                else orb.showIfSafe(orbForegroundPackage(), clearRevoke = true)
            Prefs.KEY_PAUSE,
            Prefs.KEY_CONTROL_ENABLED,
            Prefs.KEY_PULSE_ORB,
            Prefs.KEY_EXTRA_SENSITIVE, null ->
                orb.showIfSafe(orbForegroundPackage(), clearRevoke = true)
            else -> {}
        }
    }

    /**
     * Package the orb hides for: the active window, plus a live window-list scan so a focused SystemUI
     * window (shade/dialog) or a visible sensitive/self app window is seen even when the active root
     * still reports the app underneath. Our own accessibility overlay is ignored.
     */
    private fun orbForegroundPackage(): String? {
        val pkg = currentForegroundPackage()
        val models = windowModels() ?: return pkg
        val systemUiFocused = models.any {
            it.type == WindowPolicy.TYPE_SYSTEM &&
                (it.isActive || it.isFocused) &&
                it.packageName == WindowPolicy.SYSTEM_UI_PACKAGE
        }
        if (systemUiFocused) return WindowPolicy.SYSTEM_UI_PACKAGE
        val extras = Prefs.extraSensitive(this)
        val blockedApp = models.firstOrNull {
            it.type == WindowPolicy.TYPE_APPLICATION &&
                (ReadPolicy.isSelf(it.packageName) || SensitiveApps.isSensitive(it.packageName, extras))
        }?.packageName
        if (blockedApp != null) return blockedApp
        if (!ReadPolicy.isSelf(pkg)) return pkg
        // The root reports our own package when its accessibility overlay is active; only a real app
        // window of this package is the sensitive case.
        val selfAppVisible = models.any { it.type == WindowPolicy.TYPE_APPLICATION && ReadPolicy.isSelf(it.packageName) }
        return if (selfAppVisible) pkg else null
    }

    private fun hideOrbForRefusal(reason: String) {
        val orb = orbController ?: return
        if (!orb.showing) return
        val mapped = when (reason) {
            "paused" -> OrbHideReason.PAUSE
            "sensitive_window", "sensitive_app", "self_app" -> OrbHideReason.SENSITIVE_APP
            "system_ui_active" -> OrbHideReason.SYSTEM_UI
            "control_disabled" -> OrbHideReason.DISABLED
            else -> OrbHideReason.POLICY_REFUSAL
        }
        orb.hideImmediately(mapped)
    }

    private fun currentForegroundPackage(): String? {
        return try {
            val node = rootInActiveWindow ?: return null
            try { node.packageName?.toString() } finally { node.recycle() }
        } catch (_: Exception) { null }
    }

    /**
     * takeScreenshot captures every visible window, so the whole window list is checked
     * (keyboard, overlays, shade, split screen, sensitive or own-app windows), not just the active one.
     */
    private fun windowModels(): List<WindowModel>? {
        return try {
            windows.map { w ->
                val rootPkg = try {
                    val r = w.root
                    try { r?.packageName?.toString() } finally { r?.recycle() }
                } catch (_: Exception) { null }
                val rect = android.graphics.Rect()
                try { w.getBoundsInScreen(rect) } catch (_: Exception) {}
                val pkg = TouchWatchOverlay.resolveWindowPackage(
                    windowType = w.type,
                    rootPackage = rootPkg,
                    title = try { w.title?.toString() } catch (_: Exception) { null },
                    widthPx = rect.width(),
                    heightPx = rect.height(),
                    isAttached = touchOverlay.isAttached()
                )
                WindowModel(w.type, pkg, w.isFocused, w.isActive, w.id)
            }
        } catch (_: Exception) { null }
    }

    fun currentRevision(): Long = windowRevision.get()

    internal fun currentRotation(): Int {
        return try {
            getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private fun windowsRefusal(): WindowPolicy.Refusal? {
        val models = windowModels() ?: return WindowPolicy.Refusal("unknown_foreground")
        val extras = Prefs.extraSensitive(this)
        val effective = ControlPolicy.windowsForPolicy(models, extras, OneTaskAllow.get(this))
        return WindowPolicy.refusalWithDetail(
            effective, Prefs.guardOn(this), extras,
            allowOwnIndicator = touchOverlay.isAttached() || OrbGate.allowOwnOverlay(Prefs.controlIndicatorOn(this), Prefs.pulseOrbOn(this))
        )
    }

    /** Live ControlPolicy check for [scopes]; the control tools and every command step call this. */
    fun controlRefusal(scopes: Set<String>): String? = controlRefusalWithDetail(scopes)?.reason

    private fun isDeviceLocked(): Boolean =
        (getSystemService(android.content.Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isKeyguardLocked == true

    fun controlRefusalWithDetail(scopes: Set<String>): WindowPolicy.Refusal? {
        val locked = isDeviceLocked()
        if (locked && Prefs.controlEnabled(this)) {
            TimedControlGate.disableForScreenLock(this)
        }
        val refusal = ControlPolicy.refusalWithDetail(
            Prefs.pauseOn(this), Prefs.controlEnabled(this), scopes, currentForegroundPackage(),
            Prefs.extraSensitive(this), windowModels(),
            allowOwnIndicator = touchOverlay.isAttached() || OrbGate.allowOwnOverlay(Prefs.controlIndicatorOn(this), Prefs.pulseOrbOn(this)),
            approvalPending = false,
            allow = OneTaskAllow.get(this),
            netMode = Prefs.netMode(this),
            allowControlInFunnel = Prefs.allowControlInFunnel(this),
            screenLocked = locked,
            allowedPackages = Prefs.controlAllowlist(this)
        )
        if (refusal != null) {
            hideOrbForRefusal(refusal.reason)
            return refusal
        }
        touchGuard.checkRefusal()?.let { return WindowPolicy.Refusal(it) }
        return null
    }

    private val indicator by lazy { ControlIndicator(this) }

    /** Driver for the control tools; shows the live indicator (or pulse orb) while an action runs. */
    fun controlDriver(toolLabel: String): ControlDriver {
        val indicatorOn = Prefs.controlIndicatorOn(this)
        if (Prefs.pulseOrbOn(this)) {
            val sink: PulseOrbSink = try { orb() } catch (_: Exception) { PulseOrbSink.NONE }
            return AndroidControlDriver(this, sink)
        }
        if (indicatorOn) indicator.show(toolLabel)
        return AndroidControlDriver(this)
    }

    internal fun hidePulseOrbForRevoke() {
        orbController?.hideImmediately(OrbHideReason.REVOKE)
    }

    /** UI-only hook: a read tool is running, so the orb can show its READING state. Never throws. */
    internal fun notifyOrbRead(tool: String) {
        try {
            orbController?.onRead(tool)
        } catch (_: Exception) {
            // Animation is best effort and never affects the read itself.
        }
    }

    internal fun rootNode(): AccessibilityNodeInfo? = try { rootInActiveWindow } catch (_: Exception) { null }
    internal fun foregroundPackage(): String? = currentForegroundPackage()
    /**
     * Unblocks the waiting gesture latch immediately so dispatch() returns false and no further steps
     * execute. Note: Android's AccessibilityService.dispatchGesture() has no programmatic cancel() API;
     * Android's InputDispatcher itself cancels an in-flight gesture on real user touch via onCancelled().
     */
    internal fun cancelActiveGesture() {
        activeGestureCancelled = true
        activeGestureLatch?.countDown()
    }

    private fun isDebuggable(): Boolean =
        (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private fun onOverlayOutsideTouch(rawX: Float, rawY: Float, eventTimeMs: Long, deviceId: Int) {
        if (isDebuggable()) {
            android.util.Log.d(
                "NabdTouchDiag",
                "ACTION_OUTSIDE deviceId=$deviceId gestureActive=$gestureDispatchActive"
            )
        }
        // Per Android docs, deviceId == 0 indicates an event not from a physical input device;
        // all other deviceId values are arbitrary and must never be treated as synthetic.
        if (gestureDispatchActive && !syntheticTouchMatched && deviceId == 0) {
            syntheticTouchMatched = true
            return
        }
        touchGuard.onRealUserTouch()
    }

    internal fun dispatch(gesture: android.accessibilityservice.GestureDescription): Boolean {
        if (touchGuard.checkRefusal() != null) return false
        val latch = java.util.concurrent.CountDownLatch(1)
        var done = false
        activeGestureCancelled = false
        syntheticTouchMatched = false
        gestureDispatchActive = true
        activeGestureLatch = latch
        return try {
            if (isDebuggable()) android.util.Log.d("NabdTouchDiag", "dispatch_start")
            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: android.accessibilityservice.GestureDescription?) {
                    if (isDebuggable()) android.util.Log.d("NabdTouchDiag", "dispatch_onCompleted")
                    done = true
                    latch.countDown()
                }
                override fun onCancelled(g: android.accessibilityservice.GestureDescription?) {
                    if (isDebuggable()) android.util.Log.d("NabdTouchDiag", "dispatch_onCancelled")
                    // Any gesture cancellation triggers a precautionary stop, without attributing
                    // the cancellation to a specific cause.
                    if (gestureDispatchActive) {
                        touchGuard.onRealUserTouch()
                    }
                    latch.countDown()
                }
            }, null)
            if (!ok) return false
            latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
            done && !activeGestureCancelled && touchGuard.checkRefusal() == null
        } finally {
            gestureDispatchActive = false
            syntheticTouchMatched = false
            activeGestureLatch = null
        }
    }

    private fun denied(pkg: String?): String? = ReadPolicy.refusal(
        Prefs.pauseOn(this), Prefs.guardOn(this), pkg, Prefs.extraSensitive(this),
        OneTaskAllow.get(this), screenLocked = isDeviceLocked()
    )

    fun readTree(mode: String = "full"): String {
        if (Prefs.pauseOn(this)) return refusal("paused")
        if (isDeviceLocked()) return refusal("screen_locked")
        if (mode == "interactive") {
            val pkg = currentForegroundPackage()
            denied(pkg)?.let { return refusal(it) }
            val revision = windowRevision.get()
            val screen = AndroidControlDriver(this).snapshot() ?: return refusal("unknown_foreground")
            val laterReason = denied(currentForegroundPackage())
            if (laterReason != null) return refusal(laterReason)
            if (revision != windowRevision.get() || screen.packageName != currentForegroundPackage()) {
                return refusal("window_changed")
            }
            val interactive = InteractiveSnapshotStore.global.capture(screen)
            return InteractiveSnapshotStore.toInteractiveJson(interactive).toString()
        }
        // Check the same root that is serialized, rather than querying the active window twice.
        val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: return refusal("unknown_foreground")
        return try {
            val pkg = root.packageName?.toString()
            denied(pkg)?.let { return refusal(it) }
            val revision = windowRevision.get()
            val node = buildNode(root)
            val laterReason = denied(currentForegroundPackage())
            if (laterReason != null) return refusal(laterReason)
            if (revision != windowRevision.get() || pkg != currentForegroundPackage()) return refusal("window_changed")
            ScreenTreeSerializer.toJson(node)
        } catch (_: Exception) {
            refusal("read_failed")
        } finally { root.recycle() }
    }

    /** Returns JSON with either jpegBase64 or a structured refusal. */
    fun screenshot(maxWidth: Int, onResult: (String) -> Unit) {
        if (maxWidth !in 1..4096) { onResult(refusal("invalid_width")); return }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) { onResult(refusal("unsupported")); return }
        if (isDeviceLocked()) { onResult(refusal("screen_locked")); return }
        val pkg = currentForegroundPackage()
        denied(pkg)?.let { onResult(refusal(it)); return }
        windowsRefusal()?.let { onResult(refusal(it.reason, it.detail)); return }
        val revision = windowRevision.get()
        // The orb must never appear in the captured frame: hide it synchronously and restore it
        // when the capture callback returns (or after the controller's own safety timeout).
        val orb = orbController
        orb?.suppressForScreenshot()
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    var hardware: Bitmap? = null
                    var software: Bitmap? = null
                    var scaled: Bitmap? = null
                    val result = try {
                        val laterPkg = currentForegroundPackage()
                        val reason = denied(laterPkg)?.let { WindowPolicy.Refusal(it) } ?: windowsRefusal()
                        when {
                            reason != null -> refusal(reason.reason, reason.detail)
                            pkg != laterPkg || revision != windowRevision.get() -> refusal("window_changed")
                            else -> {
                                hardware = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                                software = hardware?.copy(Bitmap.Config.ARGB_8888, false)
                                val src = software
                                if (src == null) refusal("capture_failed") else {
                                    scaled = if (src.width > maxWidth) Bitmap.createScaledBitmap(
                                        src, maxWidth, (src.height.toLong() * maxWidth / src.width).toInt().coerceAtLeast(1), true
                                    ) else src
                                    val out = ByteArrayOutputStream()
                                    if (scaled?.compress(Bitmap.CompressFormat.JPEG, 80, out) != true) refusal("capture_failed")
                                    else if (denied(currentForegroundPackage()) != null || windowsRefusal() != null || pkg != currentForegroundPackage() || revision != windowRevision.get()) refusal("window_changed")
                                    else "{\"jpegBase64\":\"${Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)}\"}"
                                }
                            }
                        }
                    } catch (_: Exception) { refusal("capture_failed") }
                    finally {
                        if (scaled !== software) scaled?.recycle()
                        software?.recycle()
                        hardware?.recycle()
                        screenshot.hardwareBuffer.close()
                        orb?.resumeAfterScreenshot()
                    }
                    onResult(result)
                }
                override fun onFailure(errorCode: Int) {
                    orb?.resumeAfterScreenshot()
                    onResult(refusal("capture_failed"))
                }
            })
        } catch (_: Exception) {
            orb?.resumeAfterScreenshot()
            onResult(refusal("capture_failed"))
        }
    }

    private fun buildNode(info: AccessibilityNodeInfo): ScreenNode? = ScreenTreeBuilder.build(InfoSource(info))

    private fun refusal(reason: String, detail: String? = null): String =
        ToolsDispatcher.refusalText(reason, detail)
}
