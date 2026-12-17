package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingMotionStateTest {
    private val texts = listOf("a", "b", "c")

    @Test fun phaseBoundaries() {
        assertEquals(OnboardingMotionState.Phase.EMERGE, OnboardingMotionState.phaseAt(0L, false))
        assertEquals(OnboardingMotionState.Phase.EMERGE, OnboardingMotionState.phaseAt(699L, false))
        assertEquals(OnboardingMotionState.Phase.MORPH, OnboardingMotionState.phaseAt(700L, false))
        assertEquals(OnboardingMotionState.Phase.MORPH, OnboardingMotionState.phaseAt(1499L, false))
        assertEquals(OnboardingMotionState.Phase.FLOAT, OnboardingMotionState.phaseAt(1500L, false))
        assertEquals(OnboardingMotionState.Phase.FLOAT, OnboardingMotionState.phaseAt(Long.MAX_VALUE / 2, false))
        assertEquals(OnboardingMotionState.Phase.EMERGE, OnboardingMotionState.phaseAt(-1L, false))
        assertEquals(OnboardingMotionState.Phase.FLOAT, OnboardingMotionState.phaseAt(0L, true))
        assertEquals(OnboardingMotionState.Phase.FLOAT, OnboardingMotionState.phaseAt(100L, true))
        assertEquals(OnboardingMotionState.Phase.FLOAT, OnboardingMotionState.phaseAt(Long.MAX_VALUE / 2, true))
        assertEquals(OnboardingMotionState.Phase.FLOAT, OnboardingMotionState.phaseAt(-1L, true))
    }

    @Test fun morphProgress() {
        assertEquals(0f, OnboardingMotionState.morphProgress(0L, false), 0f)
        assertEquals(0f, OnboardingMotionState.morphProgress(350L, false), 0f)
        assertEquals(0f, OnboardingMotionState.morphProgress(700L, false), 0f)
        val mid = OnboardingMotionState.morphProgress(1100L, false)
        assertTrue("mid morph should be > 0 and < 1, was $mid", mid in 0f..1f && mid > 0f)
        assertEquals(1f, OnboardingMotionState.morphProgress(1500L, false), 0f)
        assertEquals(1f, OnboardingMotionState.morphProgress(Long.MAX_VALUE / 2, false), 0f)
        assertEquals(0f, OnboardingMotionState.morphProgress(-1L, false), 0f)
        assertEquals(1f, OnboardingMotionState.morphProgress(0L, true), 0f)
        assertEquals(1f, OnboardingMotionState.morphProgress(Long.MAX_VALUE / 2, true), 0f)
        assertEquals(1f, OnboardingMotionState.morphProgress(-1L, true), 0f)
    }

    @Test fun dotScaleAndGlowAlphaClampAndReduced() {
        for (e in longArrayOf(-1L, 0L, 1L, 350L, 699L, 700L, 1100L, 1499L, 1500L, 5000L, Long.MAX_VALUE / 2)) {
            for (reduced in listOf(false, true)) {
                val dot = OnboardingMotionState.dotScale(e, reduced)
                val glow = OnboardingMotionState.glowAlpha(e, reduced)
                assertTrue("dotScale out of range at $e reduced=$reduced: $dot", dot in 0f..1f)
                assertTrue("glowAlpha out of range at $e reduced=$reduced: $glow", glow in 0f..1f)
            }
        }
        assertEquals(1f, OnboardingMotionState.dotScale(0L, true), 0f)
        assertEquals(1f, OnboardingMotionState.glowAlpha(0L, true), 0f)
        assertEquals(1f, OnboardingMotionState.dotScale(Long.MAX_VALUE / 2, true), 0f)
        assertEquals(1f, OnboardingMotionState.glowAlpha(Long.MAX_VALUE / 2, true), 0f)
    }

    @Test fun floatOffsetDp() {
        assertEquals(0f, OnboardingMotionState.floatOffsetDp(0L, false), 0f)
        assertEquals(0f, OnboardingMotionState.floatOffsetDp(1499L, false), 0f)
        assertEquals(0f, OnboardingMotionState.floatOffsetDp(0L, true), 0f)
        for (e in listOf(1500L, 1501L, 3200L, 10000L, Long.MAX_VALUE / 2)) {
            val off = OnboardingMotionState.floatOffsetDp(e, false)
            assertTrue("float offset bounded at $e: $off", off in -6f..6f)
            assertTrue("float offset finite at $e", off.isFinite())
        }
        assertEquals(0f, OnboardingMotionState.floatOffsetDp(Long.MAX_VALUE / 2, true), 0f)
    }

    @Test fun bubbleIndexAt() {
        assertEquals(0, OnboardingMotionState.bubbleIndexAt(0L, texts.size, false))
        assertEquals(0, OnboardingMotionState.bubbleIndexAt(1499L, texts.size, false))
        assertEquals(1, OnboardingMotionState.bubbleIndexAt(4000L, texts.size, false))
        assertEquals(2, OnboardingMotionState.bubbleIndexAt(6500L, texts.size, false))
        assertEquals(0, OnboardingMotionState.bubbleIndexAt(9000L, texts.size, false))
        assertEquals(1, OnboardingMotionState.bubbleIndexAt(11500L, texts.size, false))
        assertEquals(1, OnboardingMotionState.bubbleIndexAt(4000L, 1, false))
        assertEquals(0, OnboardingMotionState.bubbleIndexAt(4000L, 1, true))
        assertEquals(0, OnboardingMotionState.bubbleIndexAt(4000L, 0, false))
        assertEquals(0, OnboardingMotionState.bubbleIndexAt(4000L, -3, false))
        assertEquals(0, OnboardingMotionState.bubbleIndexAt(0L, texts.size, true))
    }

    @Test fun bubbleIntroAlpha() {
        assertEquals(0f, OnboardingMotionState.bubbleIntroAlpha(0L, false), 0f)
        assertEquals(0f, OnboardingMotionState.bubbleIntroAlpha(-1L, false), 0f)
        assertEquals(0f, OnboardingMotionState.bubbleIntroAlpha(1100L, false), 0f)
        val mid = OnboardingMotionState.bubbleIntroAlpha(1300L, false)
        assertTrue("mid intro alpha should be in 0..1, was $mid", mid in 0f..1f && mid > 0f)
        assertEquals(1f, OnboardingMotionState.bubbleIntroAlpha(1500L, false), 0f)
        assertEquals(1f, OnboardingMotionState.bubbleIntroAlpha(2000L, false), 0f)
        assertEquals(1f, OnboardingMotionState.bubbleIntroAlpha(Long.MAX_VALUE / 2, false), 0f)
        assertEquals(1f, OnboardingMotionState.bubbleIntroAlpha(0L, true), 0f)
        assertEquals(1f, OnboardingMotionState.bubbleIntroAlpha(-5L, true), 0f)
        assertEquals(1f, OnboardingMotionState.bubbleIntroAlpha(Long.MAX_VALUE / 2, true), 0f)
    }

    @Test fun contentAlpha() {
        assertEquals(0f, OnboardingMotionState.contentAlpha(1200L, false), 0f)
        val mid = OnboardingMotionState.contentAlpha(1450L, false)
        assertTrue("mid content alpha should be in 0..1, was $mid", mid in 0f..1f && mid > 0f)
        assertEquals(1f, OnboardingMotionState.contentAlpha(1700L, false), 0f)
        assertEquals(1f, OnboardingMotionState.contentAlpha(Long.MAX_VALUE / 2, false), 0f)
        assertEquals(1f, OnboardingMotionState.contentAlpha(0L, true), 0f)
        assertEquals(1f, OnboardingMotionState.contentAlpha(Long.MAX_VALUE / 2, true), 0f)
    }
}