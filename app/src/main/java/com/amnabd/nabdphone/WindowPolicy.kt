package com.amnabd.nabdphone

/** Simplified view of an AccessibilityWindowInfo so the policy runs on the JVM. */
data class WindowModel(
    val type: Int,
    val packageName: String?,
    val isFocused: Boolean,
    val isActive: Boolean,
    val id: Int? = null
)

/**
 * Decides whether the whole display may be captured. takeScreenshot grabs every visible
 * window (keyboard, overlays, notification shade, split screen), so checking only the
 * active window's package is not enough. Any doubt refuses (fail closed).
 *
 * Window type values mirror AccessibilityWindowInfo.TYPE_* (API 28-36).
 */
object WindowPolicy {
    const val TYPE_APPLICATION = 1
    const val TYPE_INPUT_METHOD = 2
    const val TYPE_SYSTEM = 3
    const val TYPE_ACCESSIBILITY_OVERLAY = 4
    const val TYPE_SPLIT_SCREEN_DIVIDER = 5
    const val TYPE_MAGNIFICATION_OVERLAY = 6

    const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    const val MAX_OVERLAY_DETAIL = 100

    data class Refusal(val reason: String, val detail: String? = null)

    /** Highest priority first. */
    private val priority = listOf(
        "self_app", "sensitive_window", "ime_visible", "overlay_present",
        "system_ui_active", "multi_window", "unknown_foreground"
    )

    /**
     * [allowOwnIndicator] lets the control indicator through: only a TYPE_ACCESSIBILITY_OVERLAY window of this
     * app itself is skipped. Any other overlay, and any other window of this app, is still refused.
     */
    fun refusal(windows: List<WindowModel>, guard: Boolean, extras: List<String>, allowOwnIndicator: Boolean = false, allowIme: Boolean = false): String? =
        refusalWithDetail(windows, guard, extras, allowOwnIndicator, allowIme)?.reason

    fun refusalWithDetail(
        windows: List<WindowModel>,
        guard: Boolean,
        extras: List<String>,
        allowOwnIndicator: Boolean = false,
        allowIme: Boolean = false
    ): Refusal? {
        if (windows.isEmpty()) return Refusal("unknown_foreground")
        val reasons = HashSet<String>()
        val overlayWindows = ArrayList<WindowModel>()
        var appWindows = 0
        for (w in windows) {
            val pkg = w.packageName
            if (allowOwnIndicator && w.type == TYPE_ACCESSIBILITY_OVERLAY && pkg == ReadPolicy.SELF_PACKAGE) continue
            if (ReadPolicy.isSelf(pkg)) reasons.add("self_app")
            when (w.type) {
                TYPE_APPLICATION -> {
                    appWindows++
                    if (pkg.isNullOrBlank()) reasons.add("unknown_foreground")
                    else if (guard && SensitiveApps.isSensitive(pkg, extras)) reasons.add("sensitive_window")
                }
                // A visible keyboard is normal while acting (reads still refuse it: the screenshot would show typed text).
                TYPE_INPUT_METHOD -> if (!allowIme) reasons.add("ime_visible")
                TYPE_ACCESSIBILITY_OVERLAY, TYPE_MAGNIFICATION_OVERLAY -> {
                    reasons.add("overlay_present")
                    overlayWindows.add(w)
                }
                TYPE_SPLIT_SCREEN_DIVIDER -> reasons.add("multi_window")
                TYPE_SYSTEM -> if (w.isActive || w.isFocused) {
                    // Status/navigation bars and permanent launcher windows sit inactive/unfocused;
                    // only an active or focused SystemUI or system overlay can cover or intercept the foreground.
                    if (pkg == SYSTEM_UI_PACKAGE) reasons.add("system_ui_active")
                    else {
                        reasons.add("overlay_present")
                        overlayWindows.add(w)
                    }
                }
                else -> {
                    reasons.add("overlay_present")
                    overlayWindows.add(w)
                }
            }
        }
        if (appWindows == 0) reasons.add("unknown_foreground")
        if (appWindows > 1) reasons.add("multi_window")
        val reason = priority.firstOrNull { it in reasons } ?: return null
        val detail = if (reason == "overlay_present") formatOverlayDetail(overlayWindows) else null
        return Refusal(reason, detail)
    }

    fun formatOverlayDetail(windows: List<WindowModel>): String? {
        if (windows.isEmpty()) return null
        val entries = windows.map { w ->
            val typeLabel = when (w.type) {
                TYPE_APPLICATION -> "TYPE_APPLICATION"
                TYPE_INPUT_METHOD -> "TYPE_INPUT_METHOD"
                TYPE_SYSTEM -> "TYPE_SYSTEM"
                TYPE_ACCESSIBILITY_OVERLAY -> "TYPE_ACCESSIBILITY_OVERLAY"
                TYPE_SPLIT_SCREEN_DIVIDER -> "TYPE_SPLIT_SCREEN_DIVIDER"
                TYPE_MAGNIFICATION_OVERLAY -> "TYPE_MAGNIFICATION_OVERLAY"
                else -> "TYPE_${w.type}"
            }
            val pkg = OperationLogFormat.clean(w.packageName, 64).ifBlank { "?" }
            "$typeLabel:$pkg"
        }
        val joined = entries.joinToString(", ")
        return if (joined.length <= MAX_OVERLAY_DETAIL) joined
        else joined.take(MAX_OVERLAY_DETAIL - 3) + "..."
    }
}
