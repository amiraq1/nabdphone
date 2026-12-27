package com.amnabd.nabdphone

/** Pure policy shared by tree and screenshot paths. Unknown foreground always fails closed. */
object ReadPolicy {
    const val DEFAULT_GUARD = true
    const val DEFAULT_PAUSE = false

    /**
     * This app's own package. It is refused unconditionally (even with the sensitive guard
     * off) because MainActivity shows the pairing code, and window capture protection would not stop the
     * accessibility tree or AccessibilityService.takeScreenshot.
     */
    const val SELF_PACKAGE = "com.amnabd.nabdphone"

    fun isSelf(packageName: String?): Boolean =
        packageName != null && (packageName == SELF_PACKAGE || packageName.startsWith("$SELF_PACKAGE."))

    /**
     * [allow] is the in-memory One-Task Allow. When supplied, a protected app is permitted only while
     * an active, unexpired allow matches it; otherwise the structured reason is `sensitive_app_blocked`.
     * The self app and hard-blocked packages can never be permitted.
     */
    fun refusal(
        paused: Boolean,
        guard: Boolean,
        packageName: String?,
        extras: List<String>,
        allow: OneTaskAllowManager? = null,
        screenLocked: Boolean = false
    ): String? = when {
        paused -> "paused"
        screenLocked -> "screen_locked"
        packageName.isNullOrBlank() -> "unknown_foreground"
        isSelf(packageName) -> "self_app"
        guard && SensitiveApps.isSensitive(packageName, extras) ->
            if (allow != null) {
                if (allow.permitsRead(packageName)) null else "sensitive_app_blocked"
            } else "sensitive_app"
        else -> null
    }
}
