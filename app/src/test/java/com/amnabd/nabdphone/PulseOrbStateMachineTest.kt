package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PulseOrbStateMachineTest {
    @Test fun toolToAnimationMapping() {
        assertEquals(OrbAnimation.TAP, PulseOrbStateMachine.animationFor("phone_click"))
        assertEquals(OrbAnimation.TYPE, PulseOrbStateMachine.animationFor("phone_type"))
        assertEquals(OrbAnimation.SCROLL, PulseOrbStateMachine.animationFor("phone_scroll"))
        assertEquals(OrbAnimation.OPEN_APP, PulseOrbStateMachine.animationFor("phone_open_app"))
        assertEquals(OrbAnimation.WAIT, PulseOrbStateMachine.animationFor("phone_wait"))
        assertEquals(OrbAnimation.WAIT, PulseOrbStateMachine.animationFor("phone_run_command"))
        assertEquals(OrbAnimation.WAIT, PulseOrbStateMachine.animationFor("idle"))
        assertEquals(OrbAnimation.WAIT, PulseOrbStateMachine.animationFor(null))
        assertEquals(OrbAnimation.TAP, PulseOrbStateMachine.animationFor(" PHONE_CLICK "))
    }

    @Test fun reducerStartsActionAndHidesOnComplete() {
        val started = PulseOrbStateMachine.reduce(
            OrbState(),
            OrbEvent.Action("phone_click", reducedMotion = false)
        )
        assertTrue(started.visible)
        assertEquals(OrbAnimation.TAP, started.animation)
        assertNull(started.hideReason)
        assertTrue(started.animates)

        val scroll = PulseOrbStateMachine.reduce(
            started,
            OrbEvent.Action("phone_scroll", direction = ScrollDirection.LEFT)
        )
        assertEquals(OrbAnimation.SCROLL, scroll.animation)
        assertEquals(ScrollDirection.LEFT, scroll.direction)

        val done = PulseOrbStateMachine.reduce(scroll, OrbEvent.Complete)
        assertFalse(done.visible)
        assertEquals(OrbAnimation.HIDDEN, done.animation)
        assertEquals(OrbHideReason.ACTION_COMPLETE, done.hideReason)
        assertFalse(done.animates)
    }

    @Test fun hideReasonCoversEverySecurityCondition() {
        assertEquals(OrbHideReason.PAUSE, PulseOrbStateMachine.hideReason(OrbConditions(paused = true)))
        assertEquals(OrbHideReason.DETACH, PulseOrbStateMachine.hideReason(OrbConditions(detached = true)))
        assertEquals(OrbHideReason.DISABLED, PulseOrbStateMachine.hideReason(OrbConditions(controlEnabled = false)))
        assertEquals(OrbHideReason.DISABLED, PulseOrbStateMachine.hideReason(OrbConditions(orbOn = false)))
        assertEquals(
            OrbHideReason.GUARD_TRIGGER,
            PulseOrbStateMachine.hideReason(OrbConditions(guardTriggered = true))
        )
        assertEquals(
            OrbHideReason.SYSTEM_UI,
            PulseOrbStateMachine.hideReason(OrbConditions(foregroundPackage = WindowPolicy.SYSTEM_UI_PACKAGE))
        )
        assertEquals(
            OrbHideReason.SENSITIVE_APP,
            PulseOrbStateMachine.hideReason(OrbConditions(foregroundPackage = "com.x8bit.bitwarden"))
        )
        assertEquals(
            OrbHideReason.SENSITIVE_APP,
            PulseOrbStateMachine.hideReason(OrbConditions(foregroundPackage = ReadPolicy.SELF_PACKAGE))
        )
        assertEquals(
            OrbHideReason.SENSITIVE_APP,
            PulseOrbStateMachine.hideReason(
                OrbConditions(foregroundPackage = "com.example.bank", extraSensitive = listOf("com.example.bank"))
            )
        )
        assertNull(PulseOrbStateMachine.hideReason(OrbConditions(foregroundPackage = "com.example.notes")))
        assertNull(PulseOrbStateMachine.hideReason(OrbConditions(foregroundPackage = null)))
    }

    @Test fun reducerCheckAndHideEventsHideImmediately() {
        val visible = PulseOrbStateMachine.start(
            OrbAnimation.TYPE, reducedMotion = false
        )
        val hiddenByCheck = PulseOrbStateMachine.reduce(
            visible,
            OrbEvent.Check(OrbConditions(foregroundPackage = WindowPolicy.SYSTEM_UI_PACKAGE))
        )
        assertFalse(hiddenByCheck.visible)
        assertEquals(OrbHideReason.SYSTEM_UI, hiddenByCheck.hideReason)
        assertEquals(OrbAnimation.HIDDEN, hiddenByCheck.animation)

        val hiddenByPause = PulseOrbStateMachine.reduce(visible, OrbEvent.Hide(OrbHideReason.PAUSE))
        assertFalse(hiddenByPause.visible)
        assertEquals(OrbHideReason.PAUSE, hiddenByPause.hideReason)

        val hiddenByRevoke = PulseOrbStateMachine.reduce(visible, OrbEvent.Hide(OrbHideReason.REVOKE))
        assertEquals(OrbHideReason.REVOKE, hiddenByRevoke.hideReason)
    }

    @Test fun reducedMotionPathIsStatic() {
        assertTrue(PulseOrbStateMachine.reducedMotionFor(0f))
        assertTrue(PulseOrbStateMachine.reducedMotionFor(-1f))
        assertTrue(PulseOrbStateMachine.reducedMotionFor(Float.NaN))
        assertFalse(PulseOrbStateMachine.reducedMotionFor(0.5f))
        assertFalse(PulseOrbStateMachine.reducedMotionFor(1f))
        assertFalse(PulseOrbStateMachine.reducedMotionFor(2f))
        assertEquals(0L, PulseOrbStateMachine.scaledDurationMs(500L, 0f))
        assertEquals(250L, PulseOrbStateMachine.scaledDurationMs(500L, 0.5f))
        assertEquals(1000L, PulseOrbStateMachine.scaledDurationMs(500L, 2f))

        val started = PulseOrbStateMachine.reduce(
            OrbState(),
            OrbEvent.Action("phone_click", reducedMotion = true)
        )
        assertTrue(started.visible)
        assertTrue(started.reducedMotion)
        assertFalse(started.animates)
        assertEquals(OrbAnimation.TAP, started.animation)

        val still = PulseOrbStateMachine.reduce(started, OrbEvent.ReducedMotion(true))
        assertFalse(still.animates)
        val animated = PulseOrbStateMachine.reduce(still, OrbEvent.ReducedMotion(false))
        assertTrue(animated.animates)
    }

    @Test fun boundsClampingKeepsOrbOnScreen() {
        val size = 100f
        val margin = 10f
        val min = size / 2f + margin
        val topLeft = PulseOrbStateMachine.clampCenter(-500f, -500f, size, 1080, 1920, margin)
        assertEquals(min, topLeft.x, 0.001f)
        assertEquals(min, topLeft.y, 0.001f)
        val bottomRight = PulseOrbStateMachine.clampCenter(9999f, 9999f, size, 1080, 1920, margin)
        assertEquals(1080f - min, bottomRight.x, 0.001f)
        assertEquals(1920f - min, bottomRight.y, 0.001f)
        val inside = PulseOrbStateMachine.clampCenter(500f, 600f, size, 1080, 1920, margin)
        assertEquals(500f, inside.x, 0.0f)
        assertEquals(600f, inside.y, 0.0f)
        val nan = PulseOrbStateMachine.clampCenter(Float.NaN, Float.POSITIVE_INFINITY, size, 1080, 1920, margin)
        assertEquals(540f, nan.x, 0.001f)
        assertEquals(960f, nan.y, 0.001f)
        val tiny = PulseOrbStateMachine.clampCenter(1f, 1f, size, 80, 60, margin)
        assertEquals(40f, tiny.x, 0.001f)
        assertEquals(30f, tiny.y, 0.001f)
    }

    @Test fun anchorIsTopCenterForDisplayAndOrbWidths() {
        val anchor = PulseOrbStateMachine.anchorCenter(1080, 1920, 100f, 30f)
        assertEquals(540f, anchor.x, 0.001f)
        assertEquals(80f, anchor.y, 0.001f)

        val wide = PulseOrbStateMachine.anchorCenter(2560, 1600, 216f, 64f)
        assertEquals(1280f, wide.x, 0.001f)
        assertEquals(172f, wide.y, 0.001f)

        val small = PulseOrbStateMachine.anchorCenter(400, 300, 100f, 10f)
        assertEquals(200f, small.x, 0.001f)
        assertEquals(60f, small.y, 0.001f)
    }

    @Test fun anchorTopEdgeSitsAtSmallTopMargin() {
        val density = 3f
        val margin = 4f * density
        val normalSize = PulseOrbStateMachine.orbSizePx(density, 1080, 1920)
        val normal = PulseOrbStateMachine.anchorCenter(1080, 1920, normalSize, margin)
        assertEquals(540f, normal.x, 0.001f)
        assertEquals(normalSize / 2f + margin, normal.y, 0.001f)
        assertEquals(margin, normal.y - normalSize / 2f, 0.001f)

        val smallSize = PulseOrbStateMachine.orbSizePx(density, 400, 300)
        val small = PulseOrbStateMachine.anchorCenter(400, 300, smallSize, margin)
        assertEquals(200f, small.x, 0.001f)
        assertEquals(smallSize / 2f + margin, small.y, 0.001f)
        assertEquals(margin, small.y - smallSize / 2f, 0.001f)
    }

    @Test fun anchorClampsWhenOrbIsWiderThanDisplay() {
        val wider = PulseOrbStateMachine.anchorCenter(80, 1000, 120f, 10f)
        assertEquals(40f, wider.x, 0.001f)
        assertEquals(70f, wider.y, 0.001f)

        val tooBigForBoth = PulseOrbStateMachine.anchorCenter(80, 60, 100f, 10f)
        assertEquals(40f, tooBigForBoth.x, 0.001f)
        assertEquals(30f, tooBigForBoth.y, 0.001f)

        val negativeMargin = PulseOrbStateMachine.anchorCenter(1000, 2000, 100f, -50f)
        assertEquals(500f, negativeMargin.x, 0.001f)
        assertEquals(50f, negativeMargin.y, 0.001f)

        val nanMargin = PulseOrbStateMachine.anchorCenter(1000, 2000, 100f, Float.NaN)
        assertEquals(50f, nanMargin.y, 0.001f)
    }

    @Test fun anchorRecomputesCenteredXAfterRotation() {
        val portrait = PulseOrbStateMachine.anchorCenter(1080, 2400, 216f, 96f)
        val landscape = PulseOrbStateMachine.anchorCenter(2400, 1080, 216f, 96f)
        assertEquals(540f, portrait.x, 0.001f)
        assertEquals(1200f, landscape.x, 0.001f)
        assertEquals(204f, portrait.y, 0.001f)
        assertEquals(204f, landscape.y, 0.001f)

        val portraitOffset = PulseOrbStateMachine.layoutOffsetX(portrait.x - 108f, 216f, 1080, rtl = false)
        val landscapeOffset = PulseOrbStateMachine.layoutOffsetX(landscape.x - 108f, 216f, 2400, rtl = false)
        assertEquals(432, portraitOffset)
        assertEquals(1092, landscapeOffset)
    }

    @Test fun anchorStaysPhysicallyCenteredInRtl() {
        val anchor = PulseOrbStateMachine.anchorCenter(1000, 2000, 80f, 20f)
        val left = anchor.x - 40f
        assertEquals(460f, left, 0.001f)
        assertEquals(460, PulseOrbStateMachine.layoutOffsetX(left, 80f, 1000, rtl = false))
        assertEquals(460, PulseOrbStateMachine.layoutOffsetX(left, 80f, 1000, rtl = true))
    }

    @Test fun orbSizeIsBounded() {
        val normal = PulseOrbStateMachine.orbSizePx(3f, 1080, 1920)
        assertEquals(216f, normal, 0.001f)
        val small = PulseOrbStateMachine.orbSizePx(3f, 120, 160)
        assertEquals(30f, small, 0.001f)
        assertTrue(small <= minOf(120, 160) * 0.25f)
        assertEquals(1f, PulseOrbStateMachine.orbSizePx(0f, 1, 1), 0.001f)
    }

    @Test fun layoutOffsetMirrorsForRtl() {
        assertEquals(100, PulseOrbStateMachine.layoutOffsetX(100f, 80f, 1000, rtl = false))
        assertEquals(0, PulseOrbStateMachine.layoutOffsetX(-50f, 80f, 1000, rtl = false))
        // Gravity.START resolves to RIGHT in RTL: physical left = screenWidth - x - size.
        assertEquals(820, PulseOrbStateMachine.layoutOffsetX(100f, 80f, 1000, rtl = true))
        assertEquals(320, PulseOrbStateMachine.layoutOffsetX(600f, 80f, 1000, rtl = true))
        assertEquals(920, PulseOrbStateMachine.layoutOffsetX(0f, 80f, 1000, rtl = true))
        assertEquals(0, PulseOrbStateMachine.layoutOffsetX(920f, 80f, 1000, rtl = true))
        assertEquals(0, PulseOrbStateMachine.layoutOffsetX(9999f, 80f, 1000, rtl = true))
    }

    @Test fun hideReasonPriorityIsStable() {
        val allBad = OrbConditions(
            paused = true, detached = true, controlEnabled = false, orbOn = false, guardTriggered = true,
            foregroundPackage = WindowPolicy.SYSTEM_UI_PACKAGE
        )
        assertEquals(OrbHideReason.PAUSE, PulseOrbStateMachine.hideReason(allBad))
        assertEquals(OrbHideReason.DETACH, PulseOrbStateMachine.hideReason(allBad.copy(paused = false)))
        assertEquals(OrbHideReason.DISABLED, PulseOrbStateMachine.hideReason(allBad.copy(paused = false, detached = false)))
        assertEquals(
            OrbHideReason.GUARD_TRIGGER,
            PulseOrbStateMachine.hideReason(allBad.copy(paused = false, detached = false, controlEnabled = true, orbOn = true))
        )
        assertEquals(
            OrbHideReason.SYSTEM_UI,
            PulseOrbStateMachine.hideReason(
                OrbConditions(foregroundPackage = WindowPolicy.SYSTEM_UI_PACKAGE, extraSensitive = listOf("com.example.bank"))
            )
        )
    }

    @Test fun hidePreservesReducedMotionAndStartOfHiddenIsInvisible() {
        val reduced = PulseOrbStateMachine.start(OrbAnimation.TYPE, reducedMotion = true)
        val hidden = PulseOrbStateMachine.hide(reduced, OrbHideReason.PAUSE)
        assertFalse(hidden.visible)
        assertTrue(hidden.reducedMotion)
        assertEquals(OrbHideReason.PAUSE, hidden.hideReason)

        val hiddenStart = PulseOrbStateMachine.start(OrbAnimation.HIDDEN, reducedMotion = false)
        assertFalse(hiddenStart.visible)
        assertEquals(OrbAnimation.HIDDEN, hiddenStart.animation)

        assertEquals(OrbAnimation.WAIT, PulseOrbStateMachine.animationFor("phone_global_action"))
        assertEquals(OrbAnimation.WAIT, PulseOrbStateMachine.animationFor(""))
    }

    @Test fun orbGateAllowsOwnOverlayForEitherIndicator() {
        assertFalse(OrbGate.allowOwnOverlay(indicatorOn = false, orbOn = false))
        assertTrue(OrbGate.allowOwnOverlay(indicatorOn = true, orbOn = false))
        assertTrue(OrbGate.allowOwnOverlay(indicatorOn = false, orbOn = true))
        assertTrue(OrbGate.allowOwnOverlay(indicatorOn = true, orbOn = true))
    }
}
