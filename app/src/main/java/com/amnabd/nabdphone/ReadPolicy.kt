package com.amnabd.nabdphone

/** Pure policy shared by tree and screenshot paths. Unknown foreground always fails closed. */
object ReadPolicy {
    const val DEFAULT_GUARD = true
    const val DEFAULT_PAUSE = false

    fun refusal(paused: Boolean, guard: Boolean, packageName: String?, extras: List<String>): String? = when {
        paused -> "paused"
        packageName.isNullOrBlank() -> "unknown_foreground"
        guard && SensitiveApps.isSensitive(packageName, extras) -> "sensitive_app"
        else -> null
    }
}
