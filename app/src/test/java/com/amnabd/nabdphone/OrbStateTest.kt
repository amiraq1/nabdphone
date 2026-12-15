package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbStateTest {
    private fun inputs(
        orbEnabled: Boolean = true,
        bridgeRunning: Boolean = true,
        paused: Boolean = false,
        tool: String? = null,
        control: Boolean = false,
        approval: Boolean = false,
        expanded: Boolean = false
    ) = OrbVisualInputs(orbEnabled, bridgeRunning, paused, tool, control, approval, expanded)

    @Test fun everyStateIsReachableFromTheInputs() {
        assertEquals(OrbVisualState.HIDDEN, deriveOrbVisualState(inputs(orbEnabled = false)))
        assertEquals(OrbVisualState.IDLE, deriveOrbVisualState(inputs()))
        assertEquals(OrbVisualState.READING, deriveOrbVisualState(inputs(tool = "phone_get_tree")))
        assertEquals(OrbVisualState.READING, deriveOrbVisualState(inputs(tool = "phone_get_notifications")))
        assertEquals(OrbVisualState.ACTIVE_CONTROL, deriveOrbVisualState(inputs(tool = "phone_click", control = true)))
        assertEquals(OrbVisualState.APPROVAL, deriveOrbVisualState(inputs(approval = true)))
        assertEquals(OrbVisualState.PAUSED, deriveOrbVisualState(inputs(paused = true, bridgeRunning = false)))
    }

    @Test fun hiddenWhenOrbDisabledOrBridgeStopped() {
        assertEquals(OrbVisualState.HIDDEN, deriveOrbVisualState(inputs(orbEnabled = false, approval = true, paused = true)))
        assertEquals(OrbVisualState.HIDDEN, deriveOrbVisualState(inputs(bridgeRunning = false)))
        // Paused is shown as the calm ember even though pausing stops the bridge.
        assertEquals(OrbVisualState.PAUSED, deriveOrbVisualState(inputs(bridgeRunning = false, paused = true)))
    }

    @Test fun approvalHasPriorityOverPausedAndActions() {
        assertEquals(
            OrbVisualState.APPROVAL,
            deriveOrbVisualState(inputs(approval = true, paused = true, tool = "phone_click", control = true))
        )
        assertEquals(
            OrbVisualState.APPROVAL,
            deriveOrbVisualState(inputs(approval = true, tool = "phone_get_tree"))
        )
    }

    @Test fun pausedHasPriorityOverControlAndReading() {
        assertEquals(
            OrbVisualState.PAUSED,
            deriveOrbVisualState(inputs(paused = true, tool = "phone_click", control = true))
        )
        assertEquals(
            OrbVisualState.PAUSED,
            deriveOrbVisualState(inputs(paused = true, tool = "phone_get_tree"))
        )
    }

    @Test fun controlActionWinsOverReadingTool() {
        assertEquals(
            OrbVisualState.ACTIVE_CONTROL,
            deriveOrbVisualState(inputs(tool = "phone_get_tree", control = true))
        )
    }

    @Test fun readingToolDetection() {
        assertTrue(isOrbReadingTool("phone_get_tree"))
        assertTrue(isOrbReadingTool("phone_get_notifications"))
        assertTrue(isOrbReadingTool(" PHONE_GET_TREE "))
        assertFalse(isOrbReadingTool("phone_screenshot"))
        assertFalse(isOrbReadingTool("phone_click"))
        assertFalse(isOrbReadingTool(null))
        assertFalse(isOrbReadingTool(""))
    }

    @Test fun expandedHelpersCoverAllStates() {
        // HIDDEN: never expanded, never compact, no pause button
        assertFalse(isOrbExpanded(OrbVisualState.HIDDEN, true))
        assertFalse(isOrbCompact(OrbVisualState.HIDDEN, false))
        assertFalse(shouldShowOrbPauseButton(OrbVisualState.HIDDEN, true))

        // IDLE / READING / PAUSED: compact by default, expanded by tap with pause button
        for (s in listOf(OrbVisualState.IDLE, OrbVisualState.READING, OrbVisualState.PAUSED)) {
            assertTrue(isOrbCompact(s, false))
            assertFalse(isOrbExpanded(s, false))
            assertFalse(shouldShowOrbPauseButton(s, false))
            assertFalse(isOrbCompact(s, true))
            assertTrue(isOrbExpanded(s, true))
            assertTrue(shouldShowOrbPauseButton(s, true))
        }

        // ACTIVE_CONTROL: always expanded with pause button
        assertTrue(isOrbExpanded(OrbVisualState.ACTIVE_CONTROL, false))
        assertTrue(shouldShowOrbPauseButton(OrbVisualState.ACTIVE_CONTROL, false))

        // APPROVAL: always expanded card, no pause button (approve/deny instead)
        assertTrue(isOrbExpanded(OrbVisualState.APPROVAL, false))
        assertFalse(shouldShowOrbPauseButton(OrbVisualState.APPROVAL, true))
    }

    @Test fun tapTogglesAndAutoCollapsesAfterFourSeconds() {
        var exp = OrbExpansion()
        assertFalse(exp.expanded)
        exp = toggleOrbExpansion(exp, 10_000L)
        assertTrue(exp.expanded)
        assertEquals(10_000L, exp.toggledAtMs)
        // Still expanded just before the 4 s timeout
        assertTrue(orbExpansionAt(exp, 10_000L + ORB_AUTO_COLLAPSE_MS - 1).expanded)
        // Collapsed exactly at 4 s
        val collapsed = orbExpansionAt(exp, 10_000L + ORB_AUTO_COLLAPSE_MS)
        assertFalse(collapsed.expanded)
        // Second tap collapses immediately
        val closed = toggleOrbExpansion(exp, 10_500L)
        assertFalse(closed.expanded)
        // Collapsed state never re-expands with time
        assertFalse(orbExpansionAt(closed, 99_000L).expanded)
        assertEquals(ORB_AUTO_COLLAPSE_MS, 4000L)
    }

    @Test fun approvalCountdownHelpersClamp() {
        assertEquals(60_000L, orbApprovalRemainingMs(1_060_000L, 1_000_000L))
        assertEquals(0L, orbApprovalRemainingMs(1_000_000L, 1_060_000L))
        assertEquals(1f, orbApprovalFraction(60_000L), 0.0001f)
        assertEquals(0.5f, orbApprovalFraction(30_000L), 0.0001f)
        assertEquals(0f, orbApprovalFraction(-5L), 0.0001f)
        assertEquals(0f, orbApprovalFraction(10L, ttlMs = 0L), 0.0001f)
        assertEquals(1f, orbApprovalFraction(999_999L), 0.0001f)
    }

    @Test fun windowSizePerStateAndNarrowScreenCap() {
        assertEquals(OrbSizeDp(0f, 0f), orbWindowSizeDp(OrbVisualState.HIDDEN, false, 400f))
        assertEquals(OrbSizeDp(128f, 48f), orbWindowSizeDp(OrbVisualState.IDLE, false, 400f))
        assertEquals(OrbSizeDp(300f, 64f), orbWindowSizeDp(OrbVisualState.IDLE, true, 400f))
        assertEquals(OrbSizeDp(140f, 48f), orbWindowSizeDp(OrbVisualState.READING, false, 400f))
        assertEquals(OrbSizeDp(300f, 64f), orbWindowSizeDp(OrbVisualState.ACTIVE_CONTROL, false, 400f))
        assertEquals(OrbSizeDp(128f, 48f), orbWindowSizeDp(OrbVisualState.PAUSED, false, 400f))
        assertEquals(OrbSizeDp(340f, 164f), orbWindowSizeDp(OrbVisualState.APPROVAL, false, 400f))
        // Narrow display: approval card is capped to screen width - 16dp
        assertEquals(OrbSizeDp(304f, 164f), orbWindowSizeDp(OrbVisualState.APPROVAL, false, 320f))
        // Invalid screen width falls back to 360dp
        assertEquals(OrbSizeDp(340f, 164f), orbWindowSizeDp(OrbVisualState.APPROVAL, false, Float.NaN))
    }

    @Test fun topOffsetRespectsCutoutAndStatusBar() {
        // Xiaomi 23078PND5G: cutout bottom and status bar are both 117px; gap 12px (4dp @ 3x)
        assertEquals(129f, orbTopOffsetPx(117, 117, 12f), 0.01f)
        // No cutout: below status bar
        assertEquals(84f, orbTopOffsetPx(0, 72, 12f), 0.01f)
        // Cutout taller than status bar wins
        assertEquals(142f, orbTopOffsetPx(130, 72, 12f), 0.01f)
        // Negative/NaN inputs are sanitized
        assertEquals(0f, orbTopOffsetPx(-10, -5, -3f), 0.01f)
        assertEquals(10f, orbTopOffsetPx(0, 10, Float.NaN), 0.01f)
    }
}
