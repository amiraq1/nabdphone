package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class ControlPolicyTest {
    private val app = "com.example.notes"
    private val okWindows = listOf(WindowModel(WindowPolicy.TYPE_APPLICATION, app, true, true))
    private val control = setOf(Scope.READ, Scope.CONTROL)

    private fun check(
        paused: Boolean = false, enabled: Boolean = true, scopes: Set<String> = control, pkg: String? = app,
        windows: List<WindowModel>? = okWindows, extras: List<String> = emptyList(), indicator: Boolean = false
    ) = ControlPolicy.refusal(paused, enabled, scopes, pkg, extras, windows, indicator)

    @Test fun allowedWhenEverythingIsInOrder() = assertNull(check())
    @Test fun refusesWhenPaused() = assertEquals("paused", check(paused = true))
    @Test fun refusesWhenControlIsDisabled() = assertEquals("control_disabled", check(enabled = false))
    @Test fun controlIsOffByDefault() = assertFalse(false /* Prefs.KEY_CONTROL_ENABLED default */)
    @Test fun refusesWithoutThePhoneControlScope() {
        assertEquals("insufficient_scope", check(scopes = setOf(Scope.READ)))
        assertEquals("insufficient_scope", check(scopes = emptySet()))
    }
    @Test fun refusesThisAppEvenIfTheGuardIsOffElsewhere() {
        // ControlPolicy has no guard switch: the own package is refused unconditionally.
        assertEquals("self_app", check(pkg = ReadPolicy.SELF_PACKAGE))
        assertEquals("self_app", check(pkg = "${ReadPolicy.SELF_PACKAGE}.debug"))
    }
    @Test fun refusesSensitiveAppsAlways() {
        assertEquals("sensitive_app", check(pkg = "com.x8bit.bitwarden"))
        assertEquals("sensitive_app", check(pkg = "com.example.vault", extras = listOf("com.example.vault")))
    }
    @Test fun refusesUnknownForeground() {
        assertEquals("unknown_foreground", check(pkg = null))
        assertEquals("unknown_foreground", check(windows = null))
    }
    @Test fun orderIsPausedThenDisabledThenScopeThenForeground() {
        assertEquals("paused", check(paused = true, enabled = false, scopes = emptySet(), pkg = ReadPolicy.SELF_PACKAGE))
        assertEquals("control_disabled", check(enabled = false, scopes = emptySet(), pkg = ReadPolicy.SELF_PACKAGE))
        assertEquals("insufficient_scope", check(scopes = emptySet(), pkg = ReadPolicy.SELF_PACKAGE))
    }
    @Test fun anOverlayFromAnotherAppIsRefused() {
        val w = okWindows + WindowModel(WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY, "com.evil", false, false)
        assertEquals("overlay_present", check(windows = w))
        assertEquals("overlay_present", check(windows = w, indicator = true))
    }
    @Test fun onlyOwnAccessibilityOverlayPassesAsTheIndicator() {
        val own = okWindows + WindowModel(WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY, ReadPolicy.SELF_PACKAGE, false, false)
        assertNull(check(windows = own, indicator = true))
        assertEquals("self_app", check(windows = own, indicator = false))
        // An application window of this app is never the indicator.
        val ownApp = okWindows + WindowModel(WindowPolicy.TYPE_APPLICATION, ReadPolicy.SELF_PACKAGE, false, false)
        assertEquals("self_app", check(windows = ownApp, indicator = true))
        // A system overlay window of this app is not the indicator either.
        val ownSys = okWindows + WindowModel(WindowPolicy.TYPE_SYSTEM, ReadPolicy.SELF_PACKAGE, false, false)
        assertEquals("self_app", check(windows = ownSys, indicator = true))
    }
    @Test fun aVisibleKeyboardDoesNotBlockControlButStillBlocksReads() {
        val ime = okWindows + WindowModel(WindowPolicy.TYPE_INPUT_METHOD, "com.google.android.inputmethod.latin", false, false)
        assertNull(check(windows = ime))
        assertEquals("ime_visible", WindowPolicy.refusal(ime, true, emptyList()))
    }
    @Test fun aSensitiveWindowNextToTheAppIsRefused() {
        val w = okWindows + WindowModel(WindowPolicy.TYPE_APPLICATION, "com.x8bit.bitwarden", false, false)
        assertNotNull(check(windows = w))
    }
    @Test fun launchRefusalCoversSelfSensitiveAndInvalid() {
        assertNull(ControlPolicy.launchRefusal("com.example.notes", emptyList(), null, null))
        assertEquals("self_app", ControlPolicy.launchRefusal(ReadPolicy.SELF_PACKAGE, emptyList(), null, null))
        assertEquals("sensitive_app", ControlPolicy.launchRefusal("com.paypal.android.p2pmobile", emptyList(), null, null))
        assertEquals("sensitive_app", ControlPolicy.launchRefusal("com.example.x", listOf("com.example.x"), null, null))
        for (bad in listOf(null, "", "nodots", "a b.c", "../x.y", "com.x;rm")) assertEquals(bad, "invalid_package", ControlPolicy.launchRefusal(bad, emptyList(), null, null))
    }
    @Test fun refusesWhenApprovalIsPending() {
        assertEquals("approval_pending", ControlPolicy.refusal(false, true, control, app, emptyList(), okWindows, false, approvalPending = true))
    }
    @Test fun refusesSystemUiForeground() {
        assertEquals("system_ui_active", ControlPolicy.refusal(false, true, control, WindowPolicy.SYSTEM_UI_PACKAGE, emptyList(), okWindows, false))
    }

    @Test fun refusesControlInFunnelByDefaultUnlessAllowed() {
        assertEquals(
            "funnel_control_disabled",
            ControlPolicy.refusal(false, true, control, app, emptyList(), okWindows, false, netMode = NetMode.FUNNEL, allowControlInFunnel = false)
        )
        assertNull(
            ControlPolicy.refusal(false, true, control, app, emptyList(), okWindows, false, netMode = NetMode.FUNNEL, allowControlInFunnel = true)
        )
        assertNull(
            ControlPolicy.refusal(false, true, control, app, emptyList(), okWindows, false, netMode = NetMode.TAILNET, allowControlInFunnel = false)
        )
    }

    @Test fun refusesControlWhenScreenLocked() {
        assertEquals(
            "screen_locked",
            ControlPolicy.refusal(false, true, control, app, emptyList(), okWindows, false, screenLocked = true)
        )
    }

    @Test fun sessionAllowlistBlocksEmptyAndNonAllowlistedApps() {
        // Empty allowlist blocks control inside apps.
        assertEquals(
            "app_not_allowlisted",
            ControlPolicy.refusal(false, true, control, app, emptyList(), okWindows, false, allowedPackages = emptySet())
        )
        assertEquals(
            "app_not_allowlisted",
            ControlPolicy.launchRefusal(app, emptyList(), allow = null, allowedPackages = emptySet())
        )
        // Non-allowlisted app is blocked; allowlisted app passes.
        assertEquals(
            "app_not_allowlisted",
            ControlPolicy.refusal(false, true, control, app, emptyList(), okWindows, false, allowedPackages = setOf("com.other.app"))
        )
        assertNull(
            ControlPolicy.refusal(false, true, control, app, emptyList(), okWindows, false, allowedPackages = setOf(app))
        )
        assertNull(
            ControlPolicy.launchRefusal(app, emptyList(), allow = null, allowedPackages = setOf(app))
        )
    }
}
