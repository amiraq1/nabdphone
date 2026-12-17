package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

/** E3: only policy preference keys invalidate an in-flight read. */
class WindowRevisionTest {
    @Test fun unrelatedKeysDoNotMoveTheRevision() {
        val r = WindowRevision()
        for (key in listOf("op_log", Prefs.KEY_PAIRING_WRAPPED, Prefs.KEY_PAIRING_ISSUED_AT, Prefs.KEY_PAIRING_FAILURES,
            Prefs.KEY_PAIRING_LOCKOUT_UNTIL, Prefs.KEY_PAIRING_WINDOW_UNTIL, Prefs.KEY_NET_MODE, Prefs.KEY_START_ON_BOOT, "")) {
            r.onPreferenceChanged(key)
        }
        assertEquals(0L, r.get())
    }

    @Test fun guardPauseAndExtraSensitiveKeysMoveTheRevision() {
        val r = WindowRevision()
        r.onPreferenceChanged(Prefs.KEY_GUARD)
        assertEquals(1L, r.get())
        r.onPreferenceChanged(Prefs.KEY_PAUSE)
        assertEquals(2L, r.get())
        r.onPreferenceChanged(Prefs.KEY_EXTRA_SENSITIVE)
        assertEquals(3L, r.get())
    }

    @Test fun clearedPreferencesMoveTheRevision() {
        val r = WindowRevision()
        r.onPreferenceChanged(null)
        assertEquals(1L, r.get())
    }

    @Test fun windowEventsStillMoveTheRevision() {
        val r = WindowRevision()
        r.bump()
        assertEquals(1L, r.get())
    }

    @Test fun policyKeySetIsExactlyTheThreePolicyKeys() {
        assertEquals(setOf(Prefs.KEY_GUARD, Prefs.KEY_PAUSE, Prefs.KEY_EXTRA_SENSITIVE), Prefs.POLICY_KEYS)
    }

    @Test fun ownOverlayAndNotificationBannersDoNotBumpOrCancelApproval() {
        val tracker = WindowChangeTracker()
        val app = WindowModel(WindowPolicy.TYPE_APPLICATION, "com.example.notes", isFocused = true, isActive = true, id = 1)
        val statusBar = WindowModel(WindowPolicy.TYPE_SYSTEM, WindowPolicy.SYSTEM_UI_PACKAGE, isFocused = false, isActive = false, id = 2)
        tracker.seed("com.example.notes", listOf(app, statusBar), orientation = 1, rotation = 0)

        // Pulse orb overlay appears / updates (TYPE_ACCESSIBILITY_OVERLAY of SELF_PACKAGE).
        val orb = WindowModel(WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY, ReadPolicy.SELF_PACKAGE, isFocused = false, isActive = false, id = 3)
        val e1 = tracker.onAccessibilityEvent(WindowChangeTracker.EVENT_WINDOWS_CHANGED, null, "com.example.notes", listOf(app, statusBar, orb))
        assertFalse(e1.bumpRevision)
        assertFalse(e1.cancelApproval)

        val e2 = tracker.onAccessibilityEvent(WindowChangeTracker.EVENT_WINDOW_STATE_CHANGED, ReadPolicy.SELF_PACKAGE, "com.example.notes", listOf(app, statusBar, orb))
        assertFalse(e2.bumpRevision)
        assertFalse(e2.cancelApproval)

        // Approval notification banner posted by SystemUI (inactive/unfocused TYPE_SYSTEM).
        val banner = WindowModel(WindowPolicy.TYPE_SYSTEM, WindowPolicy.SYSTEM_UI_PACKAGE, isFocused = false, isActive = false, id = 4)
        val e3 = tracker.onAccessibilityEvent(WindowChangeTracker.EVENT_WINDOW_STATE_CHANGED, WindowPolicy.SYSTEM_UI_PACKAGE, "com.example.notes", listOf(app, statusBar, orb, banner))
        assertFalse(e3.bumpRevision)
        assertFalse(e3.cancelApproval)
    }

    @Test fun foregroundPackageChangeBumpsRevisionAndCancelsApproval() {
        val tracker = WindowChangeTracker()
        val appA = WindowModel(WindowPolicy.TYPE_APPLICATION, "com.example.notes", isFocused = true, isActive = true, id = 1)
        tracker.seed("com.example.notes", listOf(appA), orientation = 1, rotation = 0)

        val appB = WindowModel(WindowPolicy.TYPE_APPLICATION, "com.example.bank", isFocused = true, isActive = true, id = 5)
        val effect = tracker.onAccessibilityEvent(WindowChangeTracker.EVENT_WINDOW_STATE_CHANGED, "com.example.bank", "com.example.bank", listOf(appB))
        assertTrue(effect.bumpRevision)
        assertTrue(effect.cancelApproval)
    }

    @Test fun selfAppActivitySwitchCancelsApprovalUnlikeOrbOverlay() {
        val tracker = WindowChangeTracker()
        val appA = WindowModel(WindowPolicy.TYPE_APPLICATION, "com.example.notes", isFocused = true, isActive = true, id = 1)
        tracker.seed("com.example.notes", listOf(appA), orientation = 1, rotation = 0)

        val selfActivity = WindowModel(WindowPolicy.TYPE_APPLICATION, ReadPolicy.SELF_PACKAGE, isFocused = true, isActive = true, id = 6)
        val effect = tracker.onAccessibilityEvent(WindowChangeTracker.EVENT_WINDOW_STATE_CHANGED, ReadPolicy.SELF_PACKAGE, ReadPolicy.SELF_PACKAGE, listOf(selfActivity))
        assertTrue(effect.bumpRevision)
        assertTrue(effect.cancelApproval)
    }

    @Test fun sameAppDialogAndActiveSystemUiBumpRevision() {
        val tracker = WindowChangeTracker()
        val app = WindowModel(WindowPolicy.TYPE_APPLICATION, "com.example.notes", isFocused = true, isActive = true, id = 1)
        tracker.seed("com.example.notes", listOf(app), orientation = 1, rotation = 0)

        val dialogEffect = tracker.onAccessibilityEvent(WindowChangeTracker.EVENT_WINDOW_STATE_CHANGED, "com.example.notes", "com.example.notes", listOf(app))
        assertTrue(dialogEffect.bumpRevision)
        assertFalse(dialogEffect.cancelApproval)

        val activeSysUi = WindowModel(WindowPolicy.TYPE_SYSTEM, WindowPolicy.SYSTEM_UI_PACKAGE, isFocused = true, isActive = true, id = 7)
        val sysEffect = tracker.onAccessibilityEvent(WindowChangeTracker.EVENT_WINDOWS_CHANGED, WindowPolicy.SYSTEM_UI_PACKAGE, "com.example.notes", listOf(app, activeSysUi))
        assertTrue(sysEffect.bumpRevision)
        assertFalse(sysEffect.cancelApproval)
    }

    @Test fun rotationCancelsApprovalAndBumpsRevision() {
        val tracker = WindowChangeTracker()
        val app = WindowModel(WindowPolicy.TYPE_APPLICATION, "com.example.notes", isFocused = true, isActive = true, id = 1)
        tracker.seed("com.example.notes", listOf(app), orientation = 1, rotation = 0)

        // Same orientation & rotation (e.g. font/night mode config change): bumps revision, does not cancel.
        val sameRot = tracker.onConfigurationChanged(orientation = 1, rotation = 0)
        assertTrue(sameRot.bumpRevision)
        assertFalse(sameRot.cancelApproval)

        // 90-degree rotation: bumps revision AND cancels approval.
        val rot90 = tracker.onConfigurationChanged(orientation = 2, rotation = 1)
        assertTrue(rot90.bumpRevision)
        assertTrue(rot90.cancelApproval)

        // 180-degree rotation (same orientation, different display rotation): bumps revision AND cancels approval.
        val rot180 = tracker.onConfigurationChanged(orientation = 2, rotation = 3)
        assertTrue(rot180.bumpRevision)
        assertTrue(rot180.cancelApproval)
    }
}