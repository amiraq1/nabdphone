package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityGlowTest {

    private fun running(control: Boolean = true) = GlowInputs(
        glowEnabled = true,
        paused = false,
        bridgeRunning = true,
        screenLocked = false,
        controlRunning = control,
        screenshotSuppressed = false,
        foregroundBlocked = false
    )

    @Test fun controlActionGlowsStrong() {
        assertEquals(GlowIntensity.STRONG, deriveGlowIntensity(running(control = true)))
    }

    @Test fun readOnlyDoesNotGlow() {
        assertEquals(GlowIntensity.HIDDEN, deriveGlowIntensity(running(control = false)))
    }

    @Test fun idleIsHiddenEvenWithControlEnabled() {
        assertEquals(GlowIntensity.HIDDEN, deriveGlowIntensity(running(control = false)))
    }

    @Test fun settingOffHides() {
        assertEquals(GlowIntensity.HIDDEN, deriveGlowIntensity(running().copy(glowEnabled = false)))
    }

    @Test fun pauseHidesImmediately() {
        assertEquals(GlowIntensity.HIDDEN, deriveGlowIntensity(running().copy(paused = true)))
    }

    @Test fun screenLockHides() {
        assertEquals(GlowIntensity.HIDDEN, deriveGlowIntensity(running().copy(screenLocked = true)))
    }

    @Test fun screenshotSuppressionHides() {
        assertEquals(
            GlowIntensity.HIDDEN,
            deriveGlowIntensity(running().copy(screenshotSuppressed = true))
        )
    }

    @Test fun blockedForegroundHides() {
        assertEquals(
            GlowIntensity.HIDDEN,
            deriveGlowIntensity(running().copy(foregroundBlocked = true))
        )
    }

    @Test fun bridgeStoppedHides() {
        assertEquals(GlowIntensity.HIDDEN, deriveGlowIntensity(running().copy(bridgeRunning = false)))
    }

    @Test fun trackerMinVisibleDurationAndConcurrentCounter() {
        val tracker = GlowTracker(minVisibleMs = 600L, safetyTimeoutMs = 30_000L)
        tracker.begin(1_000L)
        assertEquals(1, tracker.activeCount)
        assertTrue(tracker.isActive(1_000L))

        // Second concurrent control operation starts before first finishes.
        tracker.begin(1_050L)
        assertEquals(2, tracker.activeCount)

        // First finishes: still active because activeCount == 1.
        tracker.end(1_100L)
        assertEquals(1, tracker.activeCount)
        assertTrue(tracker.isActive(1_700L))

        // Second finishes at 1_150ms (before 600ms min hold at 1_600ms): stays visible until 1_600ms.
        val t2 = GlowTracker(minVisibleMs = 600L, safetyTimeoutMs = 30_000L)
        t2.begin(1_000L)
        t2.end(1_150L)
        assertEquals(0, t2.activeCount)
        assertTrue(t2.isActive(1_599L))
        assertFalse(t2.isActive(1_600L))
    }

    @Test fun trackerImmediateHideBypassesMinDuration() {
        val tracker = GlowTracker(minVisibleMs = 600L, safetyTimeoutMs = 30_000L)
        tracker.begin(1_000L)
        assertTrue(tracker.isActive(1_050L))
        tracker.hideImmediately()
        assertEquals(0, tracker.activeCount)
        assertFalse(tracker.isActive(1_050L))
    }

    @Test fun trackerSafetyTimeoutClearsLeakedOperation() {
        val tracker = GlowTracker(minVisibleMs = 600L, safetyTimeoutMs = 30_000L)
        tracker.begin(1_000L)
        assertTrue(tracker.isActive(30_999L))
        assertFalse(tracker.isActive(31_000L))
        assertEquals(0, tracker.activeCount)
    }

    @Test fun glowFrameDoesNotRefuseScreenshot() {
        val app = WindowModel(WindowPolicy.TYPE_APPLICATION, "com.example.app", true, true)
        val glow = WindowModel(
            WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY, ReadPolicy.SELF_PACKAGE, false, false
        )
        val allow = GlowGate.allowOwnOverlay(indicatorOn = false, orbOn = false, glowOn = true)
        assertTrue(allow)
        assertNull(
            WindowPolicy.refusal(
                listOf(app, glow), guard = true, extras = emptyList(),
                allowOwnIndicator = allow
            )
        )
    }

    @Test fun foreignOverlayStillRefuses() {
        val app = WindowModel(WindowPolicy.TYPE_APPLICATION, "com.example.app", true, true)
        val foreign = WindowModel(
            WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY, "com.other.overlay", false, false
        )
        assertEquals(
            "overlay_present",
            WindowPolicy.refusal(
                listOf(app, foreign), guard = true, extras = emptyList(),
                allowOwnIndicator = GlowGate.allowOwnOverlay(false, false, glowOn = true)
            )
        )
    }

    @Test fun glowOffDoesNotGrantOverlayAllowance() {
        assertEquals(false, GlowGate.allowOwnOverlay(false, false, glowOn = false))
        assertTrue(GlowGate.allowOwnOverlay(indicatorOn = true, orbOn = false, glowOn = false))
        assertTrue(GlowGate.allowOwnOverlay(indicatorOn = false, orbOn = true, glowOn = false))
    }
}
