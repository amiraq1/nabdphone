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
        val r = WindowPolicy.refusalWithDetail(listOf(app("com.example.app"), overlay), true, emptyList())
        assertEquals("overlay_present", r?.reason)
        assertEquals("TYPE_ACCESSIBILITY_OVERLAY:com.other.service", r?.detail)
    }

    @Test fun magnificationOverlayIsAlwaysRefusedWithDetail() {
        val mag = WindowModel(WindowPolicy.TYPE_MAGNIFICATION_OVERLAY, "com.android.systemui", false, false)
        val r = WindowPolicy.refusalWithDetail(listOf(app("com.example.app"), mag), true, emptyList())
        assertEquals("overlay_present", r?.reason)
        assertEquals("TYPE_MAGNIFICATION_OVERLAY:com.android.systemui", r?.detail)
    }

    @Test fun inactiveUnfocusedSystemWindowFromLauncherPasses() {
        val miuiLauncher = WindowModel(TYPE_SYSTEM, "com.miui.home", false, false)
        assertNull(WindowPolicy.refusalWithDetail(listOf(app("com.example.app"), miuiLauncher, statusBar, navBar), true, emptyList()))
        val unknownSystem = WindowModel(TYPE_SYSTEM, null, false, false)
        assertNull(WindowPolicy.refusalWithDetail(listOf(app("com.example.app"), unknownSystem, statusBar), true, emptyList()))
    }

    @Test fun focusedOrActiveForeignSystemWindowRefusesWithDetail() {
        val focused = WindowModel(TYPE_SYSTEM, "com.miui.home", isFocused = true, isActive = false)
        val rFocused = WindowPolicy.refusalWithDetail(listOf(app("com.example.app"), focused), true, emptyList())
        assertEquals("overlay_present", rFocused?.reason)
        assertEquals("TYPE_SYSTEM:com.miui.home", rFocused?.detail)

        val active = WindowModel(TYPE_SYSTEM, "com.hostile.overlay", isFocused = false, isActive = true)
        val rActive = WindowPolicy.refusalWithDetail(listOf(app("com.example.app"), active), true, emptyList())
        assertEquals("overlay_present", rActive?.reason)
        assertEquals("TYPE_SYSTEM:com.hostile.overlay", rActive?.detail)

        val unknownActive = WindowModel(TYPE_SYSTEM, null, isFocused = false, isActive = true)
        val rUnknown = WindowPolicy.refusalWithDetail(listOf(app("com.example.app"), unknownActive), true, emptyList())
        assertEquals("overlay_present", rUnknown?.reason)
        assertEquals("TYPE_SYSTEM:?", rUnknown?.detail)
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

        val focusedOnly = WindowModel(TYPE_SYSTEM, WindowPolicy.SYSTEM_UI_PACKAGE, isFocused = true, isActive = false)
        val rFocused = WindowPolicy.refusalWithDetail(listOf(app("com.example.app"), focusedOnly), true, emptyList())
        assertEquals("system_ui_active", rFocused?.reason)
        assertNull(rFocused?.detail)

        val activeOnly = WindowModel(TYPE_SYSTEM, WindowPolicy.SYSTEM_UI_PACKAGE, isFocused = false, isActive = true)
        val rActive = WindowPolicy.refusalWithDetail(listOf(app("com.example.app"), activeOnly), true, emptyList())
        assertEquals("system_ui_active", rActive?.reason)
        assertNull(rActive?.detail)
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

    @Test fun overlayPresentIncludesBoundedTypeAndPackageDetail() {
        val inactiveLauncher = WindowModel(TYPE_SYSTEM, "com.miui.home", false, false)
        val sysOverlay = WindowModel(TYPE_SYSTEM, "com.example.hud", false, true)
        val a11yOverlay = WindowModel(WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY, "com.evil.a11y", false, false)
        val r = WindowPolicy.refusalWithDetail(listOf(app("com.example.app"), inactiveLauncher, sysOverlay, a11yOverlay), true, emptyList())
        assertEquals("overlay_present", r?.reason)
        assertEquals("TYPE_SYSTEM:com.example.hud, TYPE_ACCESSIBILITY_OVERLAY:com.evil.a11y", r?.detail)

        val many = (1..10).map { WindowModel(TYPE_SYSTEM, "com.example.very.long.overlay.package.name.$it", false, true) }
        val bounded = WindowPolicy.refusalWithDetail(listOf(app("com.example.app")) + many, true, emptyList())
        assertEquals("overlay_present", bounded?.reason)
        assertTrue((bounded?.detail?.length ?: 0) <= WindowPolicy.MAX_OVERLAY_DETAIL)
        assertTrue(bounded?.detail?.endsWith("...") == true)
    }

    @Test fun nonOverlayRefusalsCarryNoWindowList() {
        val sysOverlay = WindowModel(TYPE_SYSTEM, "com.example.hud", false, true)
        val ime = WindowModel(TYPE_INPUT_METHOD, "ime", false, false)
        val imeRefusal = WindowPolicy.refusalWithDetail(listOf(app("com.example.app"), ime, sysOverlay), true, emptyList())
        assertEquals("ime_visible", imeRefusal?.reason)
        assertNull(imeRefusal?.detail)

        val selfRefusal = WindowPolicy.refusalWithDetail(listOf(app("com.amnabd.nabdphone"), sysOverlay), true, emptyList())
        assertEquals("self_app", selfRefusal?.reason)
        assertNull(selfRefusal?.detail)
    }

    @Test fun touchWatchOverlayExemptionRequiresTinyBoundsNotTitleAlone() {
        // Tiny 0x0 TYPE_ACCESSIBILITY_OVERLAY with our exact title while attached -> resolved as self and allowed when allowOwnIndicator=true.
        val tinyPkg = TouchWatchOverlay.resolveWindowPackage(
            windowType = WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY,
            rootPackage = null,
            title = TouchWatchOverlay.WINDOW_TITLE,
            widthPx = 0,
            heightPx = 0,
            isAttached = true
        )
        assertEquals(ReadPolicy.SELF_PACKAGE, tinyPkg)
        assertNull(
            WindowPolicy.refusalWithDetail(
                listOf(app("com.example.app"), WindowModel(WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY, tinyPkg, false, false)),
                guard = true, extras = emptyList(), allowOwnIndicator = true
            )
        )

        // Large 200x200 window with the same spoofed title -> NOT exempted, refused as overlay_present.
        val largePkg = TouchWatchOverlay.resolveWindowPackage(
            windowType = WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY,
            rootPackage = null,
            title = TouchWatchOverlay.WINDOW_TITLE,
            widthPx = 200,
            heightPx = 200,
            isAttached = true
        )
        assertNull(largePkg)
        val r = WindowPolicy.refusalWithDetail(
            listOf(app("com.example.app"), WindowModel(WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY, largePkg, false, false)),
            guard = true, extras = emptyList(), allowOwnIndicator = true
        )
        assertEquals("overlay_present", r?.reason)
    }
}
