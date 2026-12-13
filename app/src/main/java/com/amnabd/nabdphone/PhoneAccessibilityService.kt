package com.amnabd.nabdphone

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.util.Base64
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream

class PhoneAccessibilityService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun currentForegroundPackage(): String? {
        val node = rootInActiveWindow ?: return null
        return try { node.packageName?.toString() } finally { node.recycle() }
    }

    fun readTree(): String {
        if (Prefs.pauseOn(this)) return refusal("paused")
        val pkg = currentForegroundPackage()
        if (Prefs.guardOn(this) && SensitiveApps.isSensitive(pkg, Prefs.extraSensitive(this))) {
            return refusal("sensitive_app")
        }
        val root = rootInActiveWindow ?: return "null"
        return try {
            val node = buildNode(root)
            ScreenTreeSerializer.toJson(node)
        } finally {
            root.recycle()
        }
    }

    fun screenshot(maxWidth: Int): String? {
        if (Prefs.pauseOn(this)) return null
        val pkg = currentForegroundPackage()
        if (Prefs.guardOn(this) && SensitiveApps.isSensitive(pkg, Prefs.extraSensitive(this))) return null
        // takeScreenshot requires API 30+
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return null
        var result: String? = null
        takeScreenshot(
            android.view.Display.DEFAULT_DISPLAY,
            application.mainExecutor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    val bmp = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                    if (bmp != null) {
                        val scaled = if (bmp.width > maxWidth) {
                            val h = (bmp.height * maxWidth / bmp.width.toDouble()).toInt()
                            Bitmap.createScaledBitmap(bmp, maxWidth, h, true)
                        } else bmp
                        val out = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
                        result = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                        if (scaled !== bmp) scaled.recycle()
                        bmp.recycle()
                        screenshot.hardwareBuffer.close()
                    }
                }
                override fun onFailure(errorCode: Int) { result = null }
            }
        )
        return result
    }

    private fun buildNode(info: AccessibilityNodeInfo): ScreenNode {
        val bounds = android.graphics.Rect()
        info.getBoundsInScreen(bounds)
        val children = (0 until info.childCount).mapNotNull { i ->
            info.getChild(i)?.let { c -> buildNode(c).also { c.recycle() } }
        }
        return ScreenNode(
            className = info.className?.toString(),
            text = info.text?.toString(),
            contentDescription = info.contentDescription?.toString(),
            bounds = "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}",
            clickable = info.isClickable,
            editable = info.isEditable,
            focused = info.isFocused,
            password = info.isPassword,
            children = children
        )
    }

    private fun refusal(reason: String): String =
        "{\"refused\":true,\"reason\":\"$reason\"}"
}