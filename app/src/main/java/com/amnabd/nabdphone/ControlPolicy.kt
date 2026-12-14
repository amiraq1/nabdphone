package com.amnabd.nabdphone

/**
 * Pure gate for every control action (and for every step of a registered command).
 * Order: paused, control disabled, missing scope, ReadPolicy, WindowPolicy. The first failing check wins.
 *
 * Unlike reads, control never honours "guard off" for sensitive apps: the sensitive list is always enforced,
 * and this app itself is always refused.
 */
object ControlPolicy {
    fun refusal(
        paused: Boolean,
        controlEnabled: Boolean,
        scopes: Collection<String>,
        foregroundPackage: String?,
        extras: List<String>,
        windows: List<WindowModel>?,
        allowOwnIndicator: Boolean = false,
        approvalPending: Boolean = false
    ): String? {
        if (paused) return "paused"
        if (!controlEnabled) return "control_disabled"
        if (Scope.CONTROL !in scopes) return "insufficient_scope"
        if (approvalPending) return "approval_pending"
        if (foregroundPackage == WindowPolicy.SYSTEM_UI_PACKAGE) return "system_ui_active"
        ReadPolicy.refusal(false, true, foregroundPackage, extras)?.let { return it }
        // No window list means the screen could not be inspected: fail closed.
        if (windows == null) return "unknown_foreground"
        return WindowPolicy.refusal(windows, true, extras, allowOwnIndicator, allowIme = true)
    }

    private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    /** Whether [pkg] may be opened by phone_open_app or a command's launch step. Never this app, never a sensitive one. */
    fun launchRefusal(pkg: String?, extras: List<String>): String? = when {
        pkg.isNullOrBlank() || pkg.length > 255 || !packagePattern.matches(pkg) -> "invalid_package"
        ReadPolicy.isSelf(pkg) -> "self_app"
        SensitiveApps.isSensitive(pkg, extras) -> "sensitive_app"
        else -> null
    }
}