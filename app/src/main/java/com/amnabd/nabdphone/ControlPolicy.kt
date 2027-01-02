package com.amnabd.nabdphone

/**
 * Pure gate for every control action (and for every step of a registered command).
 * Order: paused, control disabled, missing scope, ReadPolicy, WindowPolicy. The first failing check wins.
 *
 * Unlike reads, control never honours "guard off" for sensitive apps: the sensitive list is always enforced,
 * and this app itself is always refused. A sensitive app passes only with an active One-Task Allow whose
 * scope is READ_AND_CONTROL; the human ApprovalGate still applies on top for risky actions.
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
        approvalPending: Boolean = false,
        allow: OneTaskAllowManager? = null,
        netMode: NetMode = NetMode.LOCAL_ONLY,
        allowControlInFunnel: Boolean = true,
        screenLocked: Boolean = false,
        allowedPackages: Set<String>? = null
    ): String? = refusalWithDetail(
        paused, controlEnabled, scopes, foregroundPackage, extras, windows,
        allowOwnIndicator, approvalPending, allow, netMode, allowControlInFunnel, screenLocked, allowedPackages
    )?.reason

    fun refusalWithDetail(
        paused: Boolean,
        controlEnabled: Boolean,
        scopes: Collection<String>,
        foregroundPackage: String?,
        extras: List<String>,
        windows: List<WindowModel>?,
        allowOwnIndicator: Boolean = false,
        approvalPending: Boolean = false,
        allow: OneTaskAllowManager? = null,
        netMode: NetMode = NetMode.LOCAL_ONLY,
        allowControlInFunnel: Boolean = true,
        screenLocked: Boolean = false,
        allowedPackages: Set<String>? = null
    ): WindowPolicy.Refusal? {
        if (paused) return WindowPolicy.Refusal("paused")
        if (!controlEnabled) return WindowPolicy.Refusal("control_disabled")
        if (screenLocked) return WindowPolicy.Refusal("screen_locked")
        if (netMode == NetMode.FUNNEL && !allowControlInFunnel) return WindowPolicy.Refusal("funnel_control_disabled")
        if (Scope.CONTROL !in scopes) return WindowPolicy.Refusal("insufficient_scope")
        if (approvalPending) return WindowPolicy.Refusal("approval_pending")
        if (foregroundPackage == WindowPolicy.SYSTEM_UI_PACKAGE) return WindowPolicy.Refusal("system_ui_active")
        if (foregroundPackage.isNullOrBlank()) return WindowPolicy.Refusal("unknown_foreground")
        if (ReadPolicy.isSelf(foregroundPackage)) return WindowPolicy.Refusal("self_app")
        val oneTaskPermitted = allow?.permitsControl(foregroundPackage) == true
        if (SensitiveApps.isSensitive(foregroundPackage, extras)) {
            if (allow == null) return WindowPolicy.Refusal("sensitive_app")
            if (!oneTaskPermitted) return WindowPolicy.Refusal("sensitive_app_blocked")
        }
        if (allowedPackages != null && !oneTaskPermitted && foregroundPackage !in allowedPackages) {
            return WindowPolicy.Refusal("app_not_allowlisted")
        }
        // No window list means the screen could not be inspected: fail closed.
        if (windows == null) return WindowPolicy.Refusal("unknown_foreground")
        return WindowPolicy.refusalWithDetail(
            windowsForPolicy(windows, extras, allow), true, extras, allowOwnIndicator, allowIme = true
        )
    }

    /**
     * Keeps WindowPolicy unchanged: an allowed sensitive application window is presented to it as a
     * neutral non-sensitive package, while every other sensitive window is still refused.
     */
    fun windowsForPolicy(
        windows: List<WindowModel>,
        extras: List<String>,
        allow: OneTaskAllowManager?
    ): List<WindowModel> {
        if (allow == null) return windows
        return windows.map { w ->
            val pkg = w.packageName
            if (w.type == WindowPolicy.TYPE_APPLICATION && !pkg.isNullOrBlank() &&
                SensitiveApps.isSensitive(pkg, extras) && allow.permitsRead(pkg)
            ) w.copy(packageName = "com.nabdphone.allowed")
            else w
        }
    }

    private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    /** Whether [pkg] may be opened by phone_open_app or a command's launch step. One-task grants lift sensitivity only; the allowlist still applies. */
    fun launchRefusal(
        pkg: String?,
        extras: List<String>,
        allow: OneTaskAllowManager?,
        allowedPackages: Set<String>?
    ): String? {
        if (pkg.isNullOrBlank() || pkg.length > 255 || !packagePattern.matches(pkg)) return "invalid_package"
        if (ReadPolicy.isSelf(pkg)) return "self_app"
        if (SensitiveApps.isSensitive(pkg, extras)) {
            when {
                allow == null -> return "sensitive_app"
                !allow.permitsControl(pkg) -> return "sensitive_app_blocked"
            }
        }
        if (allowedPackages != null && pkg !in allowedPackages) return "app_not_allowlisted"
        return null
    }
}
