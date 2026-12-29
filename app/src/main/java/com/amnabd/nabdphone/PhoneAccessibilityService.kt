package com.amnabd.nabdphone

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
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

        /** Matches the caller's latch in AndroidBridgeBackend.screenshotTool. */
        private const val CAPTURE_TIMEOUT_MS = 20_000L

        /**
         * A frame that has not arrived this long after the orb is hidden fails the capture
         * (capture_timeout) and returns the orb, instead of hiding it for the full capture
         * timeout. Must stay below the orb controller's safety timeout so that safety
         * reveal can never land in a frame still being waited for.
         */
        private const val CAPTURE_FRAME_TIMEOUT_MS =
            PulseOrbController.SCREENSHOT_SUPPRESS_TIMEOUT_MS - 500L
    }

    private val windowRevision = WindowRevision()
    private val windowTracker = WindowChangeTracker()
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    /** Serializes gesture dispatch against control stop; see GestureGate. */
    private val gestureGate by lazy { GestureGate(stopEpochTracker) }

    /** Bumped on every explicit control stop so in-flight requests refuse after a stop. */
    internal val stopEpochTracker = ControlStopEpoch()
    internal val screenWakeSignal = ScreenWakeSignal(android.os.SystemClock::elapsedRealtimeNanos)
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        windowRevision.onPreferenceChanged(key)
        onPreferenceChanged(key)
    }
    @Volatile
    private var orbController: PulseOrbController? = null

    @Volatile
    private var glowController: ActivityGlowController? = null

    /**
     * Heavy screenshot processing (copy/scale/JPEG/Base64) runs on this pipeline's single
     * background thread; policy/window checks stay on the main thread. Created on connect,
     * stopped (refusing pending captures) on unbind/destroy.
     */
    @Volatile
    private var screenshotPipeline: ScreenshotPipeline? = null

    private fun newScreenshotPipeline(): ScreenshotPipeline = ScreenshotPipeline(
        ScreenshotPipeline.singleThreadExecutor(),
        { block -> mainHandler.post { block() } },
        { delayMs, action ->
            val runnable = Runnable { action() }
            mainHandler.postDelayed(runnable, delayMs)
            ({ mainHandler.removeCallbacks(runnable) })
        }
    )
    private fun orb(): PulseOrbController {
        orbController?.let { return it }
        return synchronized(this) {
            orbController ?: PulseOrbController(this) { orbForegroundPackage() }.also { orbController = it }
        }
    }
    private fun glow(): ActivityGlowController {
        glowController?.let { return it }
        return synchronized(this) {
            glowController ?: ActivityGlowController(
                this, { orbForegroundPackage() }, { isDeviceLocked() }
            ).also { glowController = it }
        }
    }
    override fun onServiceConnected() {
        super.onServiceConnected()
        if (screenshotPipeline == null) screenshotPipeline = newScreenshotPipeline()
        instance = this
        Prefs.prefs(this).registerOnSharedPreferenceChangeListener(settingsListener)
        windowTracker.seed(
            currentForegroundPackage(),
            windowModels(),
            resources.configuration.orientation,
            currentRotation()
        )
        orb().showIfSafe()
    }
    override fun onDestroy() {
        screenshotPipeline?.stop()
        screenshotPipeline = null
        orbController?.destroy()
        orbController = null
        glowController?.destroy()
        glowController = null
        if (instance === this) instance = null
        OneTaskAllow.get(this).revoke("accessibility_stopped")
        windowRevision.bump()
        Prefs.prefs(this).unregisterOnSharedPreferenceChangeListener(settingsListener)
        super.onDestroy()
    }
    override fun onUnbind(intent: Intent?): Boolean {
        screenshotPipeline?.stop()
        screenshotPipeline = null
        orbController?.destroy()
        orbController = null
        glowController?.destroy()
        glowController = null
        if (instance === this) instance = null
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
            screenWakeSignal.notifyWake()
            orbController?.showIfSafe(orbForegroundPackage())
            val allow = OneTaskAllow.get(this)
            if (allow.current() != null) allow.onForegroundChanged(fgPkg)
        } else if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            // Separate content-wake counter: never bump windowRevision on content changes.
            screenWakeSignal.notifyWake()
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
        glowController?.hideImmediately()
    }

    private fun onPreferenceChanged(key: String?) {
        ControlStopEpoch.applyPreferenceChange(
            key = key,
            paused = Prefs.pauseOn(this),
            controlEnabled = Prefs.controlEnabled(this),
            onStop = { stopControlGestures() }
        )
        when (key) {
            Prefs.KEY_ACTIVITY_GLOW ->
                if (!Prefs.activityGlowOn(this)) glowController?.hideImmediately()
                else glowController?.refresh()
            Prefs.KEY_CONTROL_ENABLED ->
                if (!Prefs.controlEnabled(this)) glowController?.hideImmediately()
                else glowController?.refresh()
            Prefs.KEY_PAUSE ->
                if (Prefs.pauseOn(this)) glowController?.hideImmediately()
                else glowController?.refresh()
            null ->
                if (!Prefs.activityGlowOn(this) || Prefs.pauseOn(this)) glowController?.hideImmediately()
                else glowController?.refresh()
            else -> {}
        }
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
        if (reason == "paused" || reason == "screen_locked" || reason == "control_disabled" || reason == "control_stopped") {
            glowController?.hideImmediately()
        }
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
                WindowModel(w.type, rootPkg, w.isFocused, w.isActive, w.id)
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
            allowOwnIndicator = GlowGate.allowOwnOverlay(
                Prefs.controlIndicatorOn(this), Prefs.pulseOrbOn(this), Prefs.activityGlowOn(this)
            )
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
            allowOwnIndicator = GlowGate.allowOwnOverlay(
                Prefs.controlIndicatorOn(this), Prefs.pulseOrbOn(this), Prefs.activityGlowOn(this)
            ),
            approvalPending = false,
            allow = OneTaskAllow.get(this),
            netMode = Prefs.netMode(this),
            allowControlInFunnel = Prefs.allowControlInFunnel(this),
            screenLocked = locked,
            allowedPackages = Prefs.controlAllowlistOrNull(this)
        )
        if (refusal != null) {
            hideOrbForRefusal(refusal.reason)
            return refusal
        }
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
        glowController?.hideImmediately()
    }

    /** UI-only hook: a read tool is running, so the orb can show its READING state. Never throws. */
    internal fun notifyOrbRead(tool: String) {
        try {
            orbController?.onRead(tool)
        } catch (_: Exception) {
            // Animation is best effort and never affects the read itself.
        }
    }

    internal fun beginControlGlow() {
        try {
            glow().beginControl()
        } catch (_: Exception) {
        }
    }

    internal fun endControlGlow() {
        try {
            glowController?.endControl()
        } catch (_: Exception) {
        }
    }

    internal fun rootNode(): AccessibilityNodeInfo? = try { rootInActiveWindow } catch (_: Exception) { null }
    internal fun foregroundPackage(): String? = currentForegroundPackage()
    /**
     * Unblocks the waiting gesture latch immediately so dispatch() returns false and no further steps
     * execute. Called by every explicit stop path (notification, Quick Settings tile, screen lock,
     * revoke-all). Note: Android's AccessibilityService.dispatchGesture() has no programmatic
     * cancel() API, so this releases the waiter and marks the gesture cancelled locally.
     */
    internal fun cancelActiveGesture() {
        gestureGate.cancelAll()
    }

    /** Records a control stop atomically against gesture dispatch and cancels waiters. */
    internal fun stopControlGestures() {
        gestureGate.stop()
        screenWakeSignal.notifyWake()
        glowController?.hideImmediately()
    }

    /**
     * Sends [gesture] only if no control stop happened since [entryEpoch];
     * the epoch check, registration, and send are atomic against stop.
     */
    internal fun dispatch(
        gesture: android.accessibilityservice.GestureDescription,
        entryEpoch: Long
    ): Boolean {
        val wait = gestureGate.dispatch(entryEpoch) { w ->
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: android.accessibilityservice.GestureDescription?) {
                    w.completed = true
                    w.latch.countDown()
                }
                override fun onCancelled(g: android.accessibilityservice.GestureDescription?) {
                    // The gesture itself failed (for example Android cancelled it); the control
                    // session is not halted and the next command may proceed.
                    w.latch.countDown()
                }
            }, null)
        } ?: return false
        return try {
            wait.latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
            wait.completed && !wait.cancelled
        } finally {
            gestureGate.release(wait)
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

    /**
     * Returns JSON with either jpegBase64 or a structured refusal.
     *
     * Threading: policy/window checks run on the main thread before capture, after the
     * takeScreenshot callback, and again after processing before any image is returned.
     * Only the heavy image work (hardware-buffer copy, scaling, JPEG, Base64) runs on the
     * pipeline's single background thread. Response format, dimensions, and JPEG quality
     * are unchanged. The pipeline guarantees exactly one result and orb restoration on
     * success, failure, queue-full, timeout, and service stop.
     */
    fun screenshot(maxWidth: Int, onResult: (String) -> Unit) {
        if (maxWidth !in 1..4096) { onResult(refusal("invalid_width")); return }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) { onResult(refusal("unsupported")); return }
        val pipeline = screenshotPipeline
        if (pipeline == null) { onResult(refusal("accessibility_unavailable")); return }
        val orb = orbController
        val request = pipeline.newRequest(
            timeoutMs = CAPTURE_TIMEOUT_MS,
            frameTimeoutMs = CAPTURE_FRAME_TIMEOUT_MS,
            onResult = onResult,
            resumeOrb = { orb?.resumeAfterScreenshot(); glowController?.resumeAfterScreenshot() },
            timeoutResult = refusal("capture_timeout"),
            stoppedResult = refusal("accessibility_unavailable")
        )
        // Policy/window checks and capture start on the main thread, serialized with the
        // accessibility events that bump the window revision.
        mainHandler.post {
            if (request.isAbandoned()) return@post
            if (isDeviceLocked()) { request.fail(refusal("screen_locked")); return@post }
            val pkg = currentForegroundPackage()
            denied(pkg)?.let { request.fail(refusal(it)); return@post }
            windowsRefusal()?.let { request.fail(refusal(it.reason, it.detail)); return@post }
            val revision = windowRevision.get()
            // The orb and glow frame must never appear in a captured frame: hide synchronously
            // under a reference-counted hold and wait for the next frame draw before capture.
            val hadOverlay = (orb?.showing == true) || (glowController?.showing == true)
            request.acquireOrb { orb?.suppressForScreenshot(); glowController?.suppressForScreenshot() }
            val startCapture = {
                try {
                    if (!request.isAbandoned()) {
                        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        // Main thread (mainExecutor): re-check policy/window before processing.
                        val closeBuffer = OnceAction { screenshot.hardwareBuffer.close() }
                        if (request.isAbandoned()) {
                            closeBuffer.run()
                            return
                        }
                        val laterPkg = currentForegroundPackage()
                        val reason = try {
                            denied(laterPkg)?.let { WindowPolicy.Refusal(it) } ?: windowsRefusal()
                        } catch (_: Exception) {
                            WindowPolicy.Refusal("capture_failed")
                        }
                        when {
                            reason != null -> {
                                closeBuffer.run()
                                request.fail(refusal(reason.reason, reason.detail))
                            }
                            pkg != laterPkg || revision != windowRevision.get() -> {
                                closeBuffer.run()
                                request.fail(refusal("window_changed"))
                            }
                            else -> request.submitProcessing(
                                process = {
                                    // Background thread only: copy, scale, JPEG, Base64.
                                    var hardware: Bitmap? = null
                                    var software: Bitmap? = null
                                    var scaled: Bitmap? = null
                                    try {
                                        hardware = Bitmap.wrapHardwareBuffer(
                                            screenshot.hardwareBuffer, screenshot.colorSpace
                                        )
                                        software = hardware?.copy(Bitmap.Config.ARGB_8888, false)
                                        val src = software
                                        if (src == null) null else {
                                            scaled = if (src.width > maxWidth) Bitmap.createScaledBitmap(
                                                src,
                                                maxWidth,
                                                (src.height.toLong() * maxWidth / src.width)
                                                    .toInt().coerceAtLeast(1),
                                                true
                                            ) else src
                                            val out = DirectByteArrayOutputStream(64 * 1024)
                                            if (scaled?.compress(Bitmap.CompressFormat.JPEG, 80, out) != true) {
                                                null
                                            } else {
                                                Base64.encodeToString(out.rawBuffer(), 0, out.size(), Base64.NO_WRAP)
                                            }
                                        }
                                    } finally {
                                        if (scaled !== software) scaled?.recycle()
                                        software?.recycle()
                                        hardware?.recycle()
                                        closeBuffer.run()
                                    }
                                },
                                cleanupFrame = { closeBuffer.run() },
                                finalCheck = {
                                    // Main thread, after processing, before returning any image.
                                    val finalPkg = currentForegroundPackage()
                                    if (denied(finalPkg) != null ||
                                        windowsRefusal() != null ||
                                        pkg != finalPkg ||
                                        revision != windowRevision.get()
                                    ) refusal("window_changed") else null
                                },
                                successResult = { jpegBase64 -> "{\"jpegBase64\":\"$jpegBase64\"}" },
                                failureResult = refusal("capture_failed"),
                                busyResult = refusal("capture_busy")
                            )
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        request.fail(refusal("capture_failed"))
                    }
                        })
                    }
                } catch (_: Exception) {
                    request.fail(refusal("capture_failed"))
                }
            }
            if (hadOverlay) {
                android.view.Choreographer.getInstance().postFrameCallback {
                    android.view.Choreographer.getInstance().postFrameCallback {
                        mainHandler.postDelayed({ startCapture() }, 50L)
                    }
                }
            } else {
                startCapture()
            }
        }
    }

    private fun buildNode(info: AccessibilityNodeInfo): ScreenNode? = ScreenTreeBuilder.build(InfoSource(info))

    private fun refusal(reason: String, detail: String? = null): String =
        ToolsDispatcher.refusalText(reason, detail)

    private class DirectByteArrayOutputStream(initialSize: Int) : ByteArrayOutputStream(initialSize) {
        fun rawBuffer(): ByteArray = buf
    }
}
