package com.amnabd.nabdphone

import android.accessibilityservice.AccessibilityService
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Rect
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
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> windowRevision.onPreferenceChanged(key) }
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Prefs.prefs(this).registerOnSharedPreferenceChangeListener(settingsListener)
    }
    override fun onDestroy() {
        if (instance === this) instance = null
        windowRevision.bump()
        Prefs.prefs(this).unregisterOnSharedPreferenceChangeListener(settingsListener)
        super.onDestroy()
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) windowRevision.bump()
    }
    override fun onInterrupt() { windowRevision.bump() }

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
    private fun windowsRefusal(): String? {
        val models = try {
            windows.map { w ->
                val pkg = try {
                    val r = w.root
                    try { r?.packageName?.toString() } finally { r?.recycle() }
                } catch (_: Exception) { null }
                WindowModel(w.type, pkg, w.isFocused, w.isActive)
            }
        } catch (_: Exception) { return "unknown_foreground" }
        return WindowPolicy.refusal(models, Prefs.guardOn(this), Prefs.extraSensitive(this))
    }

    private fun denied(pkg: String?): String? = ReadPolicy.refusal(
        Prefs.pauseOn(this), Prefs.guardOn(this), pkg, Prefs.extraSensitive(this)
    )

    fun readTree(): String {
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
        val pkg = currentForegroundPackage()
        denied(pkg)?.let { onResult(refusal(it)); return }
        windowsRefusal()?.let { onResult(refusal(it)); return }
        val revision = windowRevision.get()
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    var hardware: Bitmap? = null
                    var software: Bitmap? = null
                    var scaled: Bitmap? = null
                    val result = try {
                        val laterPkg = currentForegroundPackage()
                        val reason = denied(laterPkg) ?: windowsRefusal()
                        when {
                            reason != null -> refusal(reason)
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
                    }
                    onResult(result)
                }
                override fun onFailure(errorCode: Int) { onResult(refusal("capture_failed")) }
            })
        } catch (_: Exception) { onResult(refusal("capture_failed")) }
    }

    /** Adapts a live node to [NodeSource]; the builder releases (recycles) the children it fetched. */
    private class InfoSource(private val info: AccessibilityNodeInfo) : NodeSource {
        override val className get() = info.className?.toString()
        override val viewId get() = info.viewIdResourceName
        override val text get() = info.text?.toString()
        override val contentDescription get() = info.contentDescription?.toString()
        override val hint: String?
            get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) info.hintText?.toString() else null
        override val labelText: String?
            get() = try {
                info.labeledBy?.let { l -> try { l.text?.toString() } finally { l.recycle() } }
            } catch (_: Exception) { null }
        override val bounds: String
            get() = Rect().also { info.getBoundsInScreen(it) }.let { "${it.left},${it.top},${it.right},${it.bottom}" }
        override val visibleToUser get() = info.isVisibleToUser
        override val clickable get() = info.isClickable
        override val editable get() = info.isEditable
        override val focused get() = info.isFocused
        override val password get() = info.isPassword
        override val childCount get() = info.childCount
        override fun child(index: Int): NodeSource? = info.getChild(index)?.let { InfoSource(it) }
        override fun release() { info.recycle() }
    }

    private fun buildNode(info: AccessibilityNodeInfo): ScreenNode? = ScreenTreeBuilder.build(InfoSource(info))

    private fun refusal(reason: String): String = "{\"refused\":true,\"reason\":\"$reason\"}"
}
