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
    ): String? = refusalWithDetail(
        paused, controlEnabled, scopes, foregroundPackage, extras, windows, allowOwnIndicator, approvalPending
    )?.reason

    fun refusalWithDetail(
        paused: Boolean,
        controlEnabled: Boolean,
        scopes: Collection<String>,
        foregroundPackage: String?,
        extras: List<String>,
        windows: List<WindowModel>?,
        allowOwnIndicator: Boolean = false,
        approvalPending: Boolean = false
    ): WindowPolicy.Refusal? {
        if (paused) return WindowPolicy.Refusal("paused")
        if (!controlEnabled) return WindowPolicy.Refusal("control_disabled")
        if (Scope.CONTROL !in scopes) return WindowPolicy.Refusal("insufficient_scope")
        if (approvalPending) return WindowPolicy.Refusal("approval_pending")
        if (foregroundPackage == WindowPolicy.SYSTEM_UI_PACKAGE) return WindowPolicy.Refusal("system_ui_active")
        ReadPolicy.refusal(false, true, foregroundPackage, extras)?.let { return WindowPolicy.Refusal(it) }
        // No window list means the screen could not be inspected: fail closed.
        if (windows == null) return WindowPolicy.Refusal("unknown_foreground")
        return WindowPolicy.refusalWithDetail(windows, true, extras, allowOwnIndicator, allowIme = true)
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