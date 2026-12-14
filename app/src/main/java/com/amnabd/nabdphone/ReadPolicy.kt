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

    fun refusal(paused: Boolean, guard: Boolean, packageName: String?, extras: List<String>): String? = when {
        paused -> "paused"
        packageName.isNullOrBlank() -> "unknown_foreground"
        isSelf(packageName) -> "self_app"
        guard && SensitiveApps.isSensitive(packageName, extras) -> "sensitive_app"
        else -> null
    }
}