package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbAnimationMathTest {
    @Test fun handsAlternateInOppositePhaseWhileTyping() {
        // 5 Hz -> 200 ms period; quarter period = 50 ms
        val quarter = OrbAnimationMath.TYPING_PERIOD_MS / 4f
        val leftA = OrbAnimationMath.handOffset(quarter, leftHand = true, reducedMotion = false)
        val rightA = OrbAnimationMath.handOffset(quarter, leftHand = false, reducedMotion = false)
        assertTrue("left hand should be up at quarter period, got $leftA", leftA > 0.9f)
        assertTrue("right hand should be down at quarter period, got $rightA", rightA < -0.9f)
        assertEquals(0f, leftA + rightA, 0.0001f)

        val threeQuarters = OrbAnimationMath.TYPING_PERIOD_MS * 3f / 4f
        val leftB = OrbAnimationMath.handOffset(threeQuarters, leftHand = true, reducedMotion = false)
        val rightB = OrbAnimationMath.handOffset(threeQuarters, leftHand = false, reducedMotion = false)
        assertTrue(leftB < -0.9f)
        assertTrue(rightB > 0.9f)
        // Hands keep alternating (sign flips) within one period
        assertNotEquals(leftA > 0f, leftB > 0f)
    }

    @Test fun typingFrequencyIsWithinFourToSixHertz() {
        assertTrue(OrbAnimationMath.TYPING_HZ in 4f..6f)
        assertEquals(1000f / OrbAnimationMath.TYPING_HZ, OrbAnimationMath.TYPING_PERIOD_MS, 0.001f)
    }

    @Test fun handOffsetsStayWithinUnitRange() {
        for (i in 0 until 400) {
            val phase = i * 7.3f
            val l = OrbAnimationMath.handOffset(phase, true, false)
            val r = OrbAnimationMath.handOffset(phase, false, false)
            assertTrue(l in -1f..1f)
            assertTrue(r in -1f..1f)
            assertEquals(0f, l + r, 0.0001f)
        }
    }

    @Test fun reducedMotionFreezesEveryAnimation() {
        for (phase in listOf(0f, 33f, 250f, 1234f, 59_999f)) {
            assertEquals(0f, OrbAnimationMath.handOffset(phase, true, reducedMotion = true), 0f)
            assertEquals(0f, OrbAnimationMath.handOffset(phase, false, reducedMotion = true), 0f)
            assertEquals(0f, OrbAnimationMath.flameSway(phase, 2, reducedMotion = true), 0f)
            assertEquals(1f, OrbAnimationMath.breathScale(phase, reducedMotion = true), 0f)
            assertEquals(0f, OrbAnimationMath.blinkAmount(phase, reducedMotion = true), 0f)
            assertEquals(0f, OrbAnimationMath.readingPulse(phase, reducedMotion = true), 0f)
            val spark = OrbAnimationMath.spark(phase, 1, 3, reducedMotion = true)
            assertEquals(0f, spark.alpha, 0f)
            assertEquals(0f, spark.size, 0f)
        }
    }

    @Test fun blinkIsPeriodicBetweenThreeAndFiveSeconds() {
        assertTrue(OrbAnimationMath.BLINK_PERIOD_MS in 3000f..5000f)
        // Eyes open at the start of the period
        assertEquals(0f, OrbAnimationMath.blinkAmount(0f, false), 0.0001f)
        // Fully closed in the middle of the blink window
        assertEquals(1f, OrbAnimationMath.blinkAmount(OrbAnimationMath.BLINK_DURATION_MS / 2f, false), 0.0001f)
        // Open again after the blink window
        assertEquals(0f, OrbAnimationMath.blinkAmount(OrbAnimationMath.BLINK_DURATION_MS + 1f, false), 0.0001f)
        // One blink per period
        val nearNext = OrbAnimationMath.BLINK_PERIOD_MS + OrbAnimationMath.BLINK_DURATION_MS / 2f
        assertEquals(1f, OrbAnimationMath.blinkAmount(nearNext, false), 0.0001f)
        var maxBlink = 0f
        for (i in 0 until 1000) {
            val b = OrbAnimationMath.blinkAmount(i * 5f, false)
            assertTrue("blink out of range: $b", b in 0f..1f)
            if (b > maxBlink) maxBlink = b
        }
        assertTrue(maxBlink > 0.9f)
    }

    @Test fun flameSwayAndBreathStayBounded() {
        for (i in 0 until 600) {
            val phase = i * 9.7f
            for (index in 0 until 5) {
                val sway = OrbAnimationMath.flameSway(phase, index, false)
                assertTrue("sway=$sway", sway in -1f..1f)
            }
            val breath = OrbAnimationMath.breathScale(phase, false)
            assertTrue("breath=$breath", breath in 0.9f..1.1f)
            val pulse = OrbAnimationMath.readingPulse(phase, false)
            assertTrue("pulse=$pulse", pulse in 0f..1f)
        }
    }

    @Test fun flameTonguesDifferInPhase() {
        // Different tongues must not move in lockstep
        val a = OrbAnimationMath.flameSway(200f, 0, false)
        val b = OrbAnimationMath.flameSway(200f, 2, false)
        assertNotEquals(a, b)
    }

    @Test fun sparksStayWithinUnitRangeAndFadeOut() {
        for (count in 1..4) {
            for (i in 0 until 300) {
                val phase = i * 11.3f
                for (index in 0 until count) {
                    val s = OrbAnimationMath.spark(phase, index, count, false)
                    assertTrue("x=${s.xNorm}", s.xNorm in 0f..1f)
                    assertTrue("y=${s.yNorm}", s.yNorm in 0f..1f)
                    assertTrue("alpha=${s.alpha}", s.alpha in 0f..1f)
                    assertTrue("size=${s.size}", s.size in 0f..1f)
                }
            }
        }
        // A spark just born is near the bottom and opaque; near the end of life it is near the top and faint
        val birth = OrbAnimationMath.spark(0f, 0, 3, false)
        assertTrue(birth.alpha > 0.5f)
        assertTrue(birth.yNorm > 0.9f)
        val old = OrbAnimationMath.spark(OrbAnimationMath.SPARK_LIFETIME_MS - 1f, 0, 3, false)
        assertTrue(old.alpha < 0.1f)
        assertTrue(old.yNorm < 0.05f)
    }

    @Test fun safeInputsGuardNaNInfinityAndNegativeTime() {
        assertEquals(0f, OrbAnimationMath.safeFraction(Float.NaN), 0f)
        assertEquals(0f, OrbAnimationMath.safeFraction(Float.POSITIVE_INFINITY), 0f)
        assertEquals(1f, OrbAnimationMath.safeFraction(3f), 0f)
        assertEquals(0f, OrbAnimationMath.safeFraction(-2f), 0f)
        assertEquals(0f, OrbAnimationMath.safePhase(Float.NaN), 0f)
        assertEquals(0f, OrbAnimationMath.safePhase(Float.NEGATIVE_INFINITY), 0f)
        val wrapped = OrbAnimationMath.safePhase(-100f)
        assertTrue(wrapped >= 0f && wrapped < 60_000f)
        // Non-finite phase never produces NaN animation values
        val h = OrbAnimationMath.handOffset(Float.NaN, true, false)
        assertTrue(h in -1f..1f)
        val b = OrbAnimationMath.blinkAmount(Float.POSITIVE_INFINITY, false)
        assertTrue(b in 0f..1f)
    }
}
