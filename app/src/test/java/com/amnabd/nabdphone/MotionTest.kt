package com.amnabd.nabdphone

import com.amnabd.nabdphone.motion.MotionPresets
import com.amnabd.nabdphone.motion.SpringPreset
import com.amnabd.nabdphone.motion.SpringValue
import com.amnabd.nabdphone.motion.StatusPillState
import com.amnabd.nabdphone.motion.statusPillState
import org.junit.Assert.*
import org.junit.Test

class MotionTest {
    private val allPresets = listOf(
        "follow" to MotionPresets.follow,
        "settle" to MotionPresets.settle,
        "soft" to MotionPresets.soft,
        "lead" to MotionPresets.lead,
        "trail" to MotionPresets.trail,
        "pop" to MotionPresets.pop,
        "fade" to MotionPresets.fade
    )

    @Test fun everyPresetSettlesWithinTwoSecondsAt120Hz() {
        val dt = 1.0 / 120.0
        for ((name, preset) in allPresets) {
            val spring = SpringValue(0.0, preset)
            spring.setTarget(1.0)
            for (i in 0 until 240) { // 240 * (1/120) = 2.0 s
                spring.step(dt)
            }
            assertTrue("preset $name did not settle within 2s (value=${spring.value}, v=${spring.velocity})", spring.isSettled())
        }
    }

    @Test fun popOvershootsAndFollowDoesNotExceedOnePercent() {
        val dt = 1.0 / 120.0
        val pop = SpringValue(0.0, MotionPresets.pop).apply { setTarget(1.0) }
        var popMax = 0.0
        repeat(240) {
            pop.step(dt)
            if (pop.value > popMax) popMax = pop.value
        }
        assertTrue("pop should overshoot > 1.05, got $popMax", popMax > 1.05)

        val follow = SpringValue(0.0, MotionPresets.follow).apply { setTarget(1.0) }
        var followMax = 0.0
        repeat(240) {
            follow.step(dt)
            if (follow.value > followMax) followMax = follow.value
        }
        assertTrue("follow must not overshoot beyond 1%, got $followMax", followMax <= 1.01)
    }

    @Test fun overridePresetDoesNotMutateSharedPreset() {
        val original = SpringPreset(260.0, 24.0, 1.0)
        val spring = SpringValue(0.0, original)
        val override = SpringPreset(520.0, 16.0, 1.0)
        spring.setTarget(1.0, override)
        assertEquals(260.0, original.stiffness, 0.0)
        assertEquals(24.0, original.damping, 0.0)
        assertEquals(520.0, override.stiffness, 0.0)
        assertEquals(16.0, override.damping, 0.0)
    }

    @Test fun snapZeroesVelocityAndSetsTarget() {
        val spring = SpringValue(0.0, MotionPresets.pop).apply { setTarget(1.0) }
        repeat(15) { spring.step(1.0 / 120.0) }
        assertTrue(spring.velocity != 0.0)
        spring.snap(0.5)
        assertEquals(0.5, spring.value, 0.0)
        assertEquals(0.5, spring.target, 0.0)
        assertEquals(0.0, spring.velocity, 0.0)
        assertTrue(spring.isSettled())
    }

    @Test fun statusPillPriorityTableAllCombinations() {
        val bools = listOf(false, true)
        for (a11y in bools) {
            for (running in bools) {
                for (paused in bools) {
                    for (approval in bools) {
                        val expected = when {
                            approval -> StatusPillState.APPROVAL_PENDING
                            paused -> StatusPillState.PAUSED
                            !a11y -> StatusPillState.ACCESSIBILITY_OFF
                            running -> StatusPillState.BRIDGE_RUNNING
                            else -> StatusPillState.BRIDGE_STOPPED
                        }
                        assertEquals(
                            "a11y=$a11y running=$running paused=$paused approval=$approval",
                            expected,
                            statusPillState(a11y, running, paused, approval)
                        )
                    }
                }
            }
        }
    }
}
