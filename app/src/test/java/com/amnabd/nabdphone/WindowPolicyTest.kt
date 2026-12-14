package com.amnabd.nabdphone

import com.amnabd.nabdphone.WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY
import com.amnabd.nabdphone.WindowPolicy.TYPE_APPLICATION
import com.amnabd.nabdphone.WindowPolicy.TYPE_INPUT_METHOD
import com.amnabd.nabdphone.WindowPolicy.TYPE_SPLIT_SCREEN_DIVIDER
import com.amnabd.nabdphone.WindowPolicy.TYPE_SYSTEM
import org.junit.Assert.*
import org.junit.Test

/** F-04: a screenshot is allowed only when every visible window is acceptable. */
class WindowPolicyTest {
    private fun app(pkg: String?, active: Boolean = true) = WindowModel(TYPE_APPLICATION, pkg, active, active)
    private val statusBar = WindowModel(TYPE_SYSTEM, WindowPolicy.SYSTEM_UI_PACKAGE, false, false)
    private val navBar = WindowModel(TYPE_SYSTEM, WindowPolicy.SYSTEM_UI_PACKAGE, false, false)

    private fun refusal(windows: List<WindowModel>, guard: Boolean = true, extras: List<String> = emptyList()) =
        WindowPolicy.refusal(windows, guard, extras)

    @Test fun plainAppWithSystemBarsIsAllowed() {
        assertNull(refusal(listOf(app("com.example.app"), statusBar, navBar)))
    }

    @Test fun imeIsRefused() {
        val ime = WindowModel(TYPE_INPUT_METHOD, "com.google.android.inputmethod.latin", false, false)
        assertEquals("ime_visible", refusal(listOf(app("com.example.app"), ime, statusBar)))
    }

    @Test fun accessibilityOverlayIsRefused() {
        val overlay = WindowModel(TYPE_ACCESSIBILITY_OVERLAY, "com.other.service", false, false)
        assertEquals("overlay_present", refusal(listOf(app("com.example.app"), overlay)))
    }

    @Test fun applicationOverlayShownAsForeignSystemWindowIsRefused() {
        val overlay = WindowModel(TYPE_SYSTEM, "com.hostile.overlay", false, false)
        assertEquals("overlay_present", refusal(listOf(app("com.example.app"), overlay)))
        val unknownSystem = WindowModel(TYPE_SYSTEM, null, false, false)
        assertEquals("overlay_present", refusal(listOf(app("com.example.app"), unknownSystem)))
    }

    @Test fun splitScreenAndPictureInPictureAreRefused() {
        assertEquals("multi_window", refusal(listOf(app("com.example.one"), app("com.example.two", active = false))))
        val divider = WindowModel(TYPE_SPLIT_SCREEN_DIVIDER, null, false, false)
        assertEquals("multi_window", refusal(listOf(app("com.example.one"), divider)))
    }

    @Test fun sensitiveWindowIsRefusedEvenWhenNotActive() {
        val bank = app("com.chase.sig.android", active = false)
        assertEquals("sensitive_window", refusal(listOf(app("com.example.app"), bank)))
        // Not refused as sensitive when the guard is off, but still a second app window.
        assertEquals("multi_window", refusal(listOf(app("com.example.app"), bank), guard = false))
        assertEquals("sensitive_window", refusal(listOf(app("com.foo.app")), extras = listOf("com.foo.app")))
    }

    @Test fun ownAppWindowIsRefusedEvenWithGuardOff() {
        val own = app("com.amnabd.nabdphone", active = false)
        assertEquals("self_app", refusal(listOf(app("com.example.app"), own), guard = false))
        assertEquals("self_app", refusal(listOf(own), guard = false))
    }

    @Test fun openNotificationShadeIsRefused() {
        val shade = WindowModel(TYPE_SYSTEM, WindowPolicy.SYSTEM_UI_PACKAGE, true, true)
        assertEquals("system_ui_active", refusal(listOf(app("com.example.app", active = false), shade)))
    }

    @Test fun noWindowsOrNoAppWindowFailsClosed() {
        assertEquals("unknown_foreground", refusal(emptyList()))
        assertEquals("unknown_foreground", refusal(listOf(statusBar, navBar)))
        assertEquals("unknown_foreground", refusal(listOf(app(null))))
        assertEquals("unknown_foreground", refusal(listOf(app("  "))))
    }

    @Test fun mostSpecificReasonWins() {
        val ime = WindowModel(TYPE_INPUT_METHOD, "ime", false, false)
        val bank = app("com.chase.sig.android", active = false)
        assertEquals("sensitive_window", refusal(listOf(app("com.example.app"), bank, ime)))
        val own = app("com.amnabd.nabdphone", active = false)
        assertEquals("self_app", refusal(listOf(bank, own, ime)))
    }
}
