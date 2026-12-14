package com.amnabd.nabdphone

import com.amnabd.nabdphone.motion.HoldState
import com.amnabd.nabdphone.motion.HoldToConfirmStateMachine
import org.junit.Assert.*
import org.junit.Test

class HoldToConfirmTest {
    @Test fun earlyReleaseCancelsAndNeverCompletes() {
        val m = HoldToConfirmStateMachine(1000L)
        assertEquals(HoldState.Holding(0f), m.onPress(100L))
        assertEquals(HoldState.Holding(0.5f), m.onTick(600L))
        assertEquals(HoldState.Cancelled, m.onRelease())
        assertFalse(m.consumeCompletion())
        assertEquals(HoldState.Cancelled, m.onTick(2000L))
        assertFalse(m.consumeCompletion())
    }

    @Test fun fullHoldCompletesExactlyOnce() {
        val m = HoldToConfirmStateMachine(1000L)
        m.onPress(1000L)
        assertEquals(HoldState.Holding(0.99f), m.onTick(1990L))
        assertEquals(HoldState.Completed, m.onTick(2000L))
        assertTrue(m.consumeCompletion())
        assertFalse("second consume must be false", m.consumeCompletion())
        assertEquals(HoldState.Completed, m.onTick(2500L))
        assertFalse(m.consumeCompletion())
        assertEquals(HoldState.Completed, m.onRelease())
        assertFalse(m.consumeCompletion())
    }

    @Test fun rePressAfterCancelStartsFromZero() {
        val m = HoldToConfirmStateMachine(1000L)
        m.onPress(0L)
        m.onTick(800L)
        assertEquals(HoldState.Cancelled, m.onRelease())
        assertEquals(HoldState.Holding(0f), m.onPress(1000L))
        assertEquals(HoldState.Holding(0.25f), m.onTick(1250L))
    }

    @Test fun progressIsMonotonicWhileHolding() {
        val m = HoldToConfirmStateMachine(1000L)
        m.onPress(100L)
        var prev = 0f
        for (t in listOf(100L, 200L, 350L, 600L, 850L, 999L)) {
            val st = m.onTick(t) as HoldState.Holding
            assertTrue("progress must be monotonic: $prev -> ${st.progress}", st.progress >= prev)
            prev = st.progress
        }
        assertEquals(HoldState.Completed, m.onTick(1100L))
    }
}
