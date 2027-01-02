package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

/**
 * Free control mode: when on, callers pass allowedPackages = null and the allowlist check is
 * skipped. Everything else in ControlPolicy must behave exactly as before.
 */
class FreeControlModeTest {
    private val app = "com.example.notes"
    private val okWindows = listOf(WindowModel(WindowPolicy.TYPE_APPLICATION, app, true, true))
    private val control = setOf(Scope.READ, Scope.CONTROL)

    private fun refusal(pkg: String?, allowed: Set<String>?, extras: List<String> = emptyList()) =
        ControlPolicy.refusal(
            paused = false, controlEnabled = true, scopes = control, foregroundPackage = pkg,
            extras = extras, windows = listOf(WindowModel(WindowPolicy.TYPE_APPLICATION, pkg, true, true)),
            allowedPackages = allowed
        )

    @Test fun effectiveAllowlistIsNullOnlyInFreeMode() {
        assertNull(Prefs.effectiveControlAllowlist(freeControl = true, allowlist = emptySet()))
        assertNull(Prefs.effectiveControlAllowlist(freeControl = true, allowlist = setOf(app)))
        assertEquals(emptySet<String>(), Prefs.effectiveControlAllowlist(freeControl = false, allowlist = emptySet()))
        assertEquals(setOf(app), Prefs.effectiveControlAllowlist(freeControl = false, allowlist = setOf(app)))
    }

    @Test fun freeModeOffKeepsTodaysRefusal() {
        assertEquals("app_not_allowlisted", refusal(app, allowed = emptySet()))
        assertEquals("app_not_allowlisted", refusal(app, allowed = setOf("com.other.app")))
        assertNull(refusal(app, allowed = setOf(app)))
    }

    @Test fun freeModeOnSkipsTheAllowlist() {
        assertNull(refusal(app, allowed = null))
        assertNull(refusal("com.facebook.aura", allowed = null))
        assertNull(refusal("com.miui.home", allowed = null))
    }

    @Test fun sensitiveAppsStayRefusedInBothModes() {
        assertEquals("sensitive_app", refusal("com.x8bit.bitwarden", allowed = null))
        assertEquals("sensitive_app", refusal("com.x8bit.bitwarden", allowed = setOf("com.x8bit.bitwarden")))
        assertEquals(
            "sensitive_app",
            refusal("com.example.vault", allowed = null, extras = listOf("com.example.vault"))
        )
    }

    @Test fun thisAppStaysRefusedInBothModes() {
        assertEquals("self_app", refusal(ReadPolicy.SELF_PACKAGE, allowed = null))
        assertEquals("self_app", refusal(ReadPolicy.SELF_PACKAGE, allowed = setOf(ReadPolicy.SELF_PACKAGE)))
    }

    @Test fun launchRefusalFollowsTheSameMatrix() {
        assertEquals("app_not_allowlisted", ControlPolicy.launchRefusal(app, emptyList(), null, emptySet()))
        assertNull(ControlPolicy.launchRefusal(app, emptyList(), null, null))
        assertEquals("sensitive_app", ControlPolicy.launchRefusal("com.x8bit.bitwarden", emptyList(), null, null))
        assertEquals("self_app", ControlPolicy.launchRefusal(ReadPolicy.SELF_PACKAGE, emptyList(), null, null))
    }

    @Test fun oneTaskLiftsSensitivityButNeverBypassesTheLaunchAllowlist() {
        val ordinaryAllow = OneTaskAllowManager(clock = { 1_000_000L })
        assertTrue(ordinaryAllow.grant(app, 3, OneTaskAllowScope.READ_AND_CONTROL) is AllowGrantResult.Granted)
        assertEquals("app_not_allowlisted", ControlPolicy.launchRefusal(app, emptyList(), ordinaryAllow, emptySet()))

        val protectedApp = "com.example.vault"
        val sensitiveAllow = OneTaskAllowManager(clock = { 1_000_000L })
        assertTrue(sensitiveAllow.grant(protectedApp, 3, OneTaskAllowScope.READ_AND_CONTROL) is AllowGrantResult.Granted)
        assertEquals(
            "app_not_allowlisted",
            ControlPolicy.launchRefusal(protectedApp, listOf(protectedApp), sensitiveAllow, emptySet())
        )
        assertNull(
            ControlPolicy.launchRefusal(protectedApp, listOf(protectedApp), sensitiveAllow, setOf(protectedApp))
        )
        assertNull(ControlPolicy.launchRefusal(protectedApp, listOf(protectedApp), sensitiveAllow, null))
    }

    @Test fun otherGatesStillWinInFreeMode() {
        assertEquals(
            "paused",
            ControlPolicy.refusal(true, true, control, app, emptyList(), okWindows, allowedPackages = null)
        )
        assertEquals(
            "control_disabled",
            ControlPolicy.refusal(false, false, control, app, emptyList(), okWindows, allowedPackages = null)
        )
        assertEquals(
            "insufficient_scope",
            ControlPolicy.refusal(false, true, setOf(Scope.READ), app, emptyList(), okWindows, allowedPackages = null)
        )
    }

    @Test fun notificationTextShowsFreeControlIndicatorOnlyWhenActiveAndNotPaused() {
        val base = "يعمل محليًا على 127.0.0.1:8765"
        val label = "وضع التصرف الحر مفعّل"
        assertEquals(
            "$base · $label",
            BridgeStatus.formatNotificationText(base, controlEnabled = true, freeControlOn = true, paused = false, freeControlLabel = label)
        )
        assertEquals(
            base,
            BridgeStatus.formatNotificationText(base, controlEnabled = false, freeControlOn = true, paused = false, freeControlLabel = label)
        )
        assertEquals(
            base,
            BridgeStatus.formatNotificationText(base, controlEnabled = true, freeControlOn = false, paused = false, freeControlLabel = label)
        )
        assertEquals(
            base,
            BridgeStatus.formatNotificationText(base, controlEnabled = true, freeControlOn = true, paused = true, freeControlLabel = label)
        )
    }

    @Test fun freeControlRequiresControlEnabled() {
        assertFalse(Prefs.isFreeControlActive(controlEnabled = false, freeControlPref = true))
        assertFalse(Prefs.isFreeControlActive(controlEnabled = false, freeControlPref = false))
        assertFalse(Prefs.isFreeControlActive(controlEnabled = true, freeControlPref = false))
        assertTrue(Prefs.isFreeControlActive(controlEnabled = true, freeControlPref = true))
    }

    @Test fun timedSessionEndResetsFreeControlWithoutTouchingActiveSession() {
        var now = 1_000L
        val timer = TimedControl { now }

        // Start a timed session first, then enable free control during the active session.
        timer.start(TimedControl.DURATION_15_MIN_MS)
        var freeControlOn = true

        // Mid-session check must NOT clear free control.
        now += 60_000L
        assertFalse(timer.expireIfDue { freeControlOn = false })
        assertTrue(freeControlOn)

        // Expiry resets free control.
        now += TimedControl.DURATION_15_MIN_MS
        assertTrue(timer.expireIfDue { freeControlOn = false })
        assertFalse(freeControlOn)

        // Revoking control resets free control as well.
        freeControlOn = true
        timer.revokeControl { freeControlOn = false }
        assertFalse(freeControlOn)
    }
}
