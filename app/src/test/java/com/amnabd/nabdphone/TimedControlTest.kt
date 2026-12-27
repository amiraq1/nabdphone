package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimedControlTest {
    @Test
    fun startTracksRemainingAndExpiresOnceAtDeadline() {
        var now = 1_000L
        val timer = TimedControl { now }
        assertFalse(timer.isActive())
        assertNull(timer.remainingMs())

        timer.start(TimedControl.DURATION_15_MIN_MS)
        assertTrue(timer.isActive())
        assertEquals(TimedControl.DURATION_15_MIN_MS, timer.remainingMs())
        assertFalse(timer.isExpired())

        now += 60_000L
        assertEquals(TimedControl.DURATION_15_MIN_MS - 60_000L, timer.remainingMs())
        var expiredCalls = 0
        assertFalse(timer.expireIfDue { expiredCalls++ })
        assertEquals(0, expiredCalls)

        now += TimedControl.DURATION_15_MIN_MS
        assertTrue(timer.isExpired())
        assertEquals(0L, timer.remainingMs())
        assertTrue(timer.expireIfDue { expiredCalls++ })
        assertEquals(1, expiredCalls)
        assertFalse(timer.isActive())
        assertNull(timer.remainingMs())

        // Second check is a no-op.
        assertFalse(timer.expireIfDue { expiredCalls++ })
        assertEquals(1, expiredCalls)
    }

    @Test
    fun clearCancelsActiveSessionWithoutFiringOnExpired() {
        var now = 5_000L
        val timer = TimedControl { now }
        timer.start(TimedControl.DURATION_1_HOUR_MS)
        assertTrue(timer.isActive())

        timer.clear()
        assertFalse(timer.isActive())
        assertNull(timer.remainingMs())

        now += TimedControl.DURATION_1_HOUR_MS + 1_000L
        var expiredCalls = 0
        assertFalse(timer.expireIfDue { expiredCalls++ })
        assertEquals(0, expiredCalls)
    }

    @Test
    fun rejectsZeroNegativeOrOverMaxDuration() {
        val timer = TimedControl { 0L }
        var threwZero = false
        try { timer.start(0L) } catch (_: IllegalArgumentException) { threwZero = true }
        assertTrue(threwZero)

        var threwOver = false
        try { timer.start(TimedControl.MAX_DURATION_MS + 1L) } catch (_: IllegalArgumentException) { threwOver = true }
        assertTrue(threwOver)
    }

    @Test
    fun processStartResetDisablesControlUnconditionallyIncludingManualMode() {
        var persistedControlEnabled = true
        val timer = TimedControl { 1_000L }
        // Manual mode (no active timer) -> resetOnProcessStart must still disable control.
        timer.resetOnProcessStart { persistedControlEnabled = false }
        assertFalse(timer.isActive())
        assertFalse(persistedControlEnabled)

        // Timed mode -> resetOnProcessStart clears timer and disables control.
        persistedControlEnabled = true
        timer.start(TimedControl.DURATION_15_MIN_MS)
        assertTrue(timer.isActive())
        timer.resetOnProcessStart { persistedControlEnabled = false }
        assertFalse(timer.isActive())
        assertFalse(persistedControlEnabled)
    }

    @Test
    fun expiryBumpsStopEpochSoInFlightRequestRefusesEvenAfterResume() {
        var now = 1_000L
        val timer = TimedControl { now }
        val guard = TouchStopGuard(isMonitoringAvailable = { true })
        val entryEpoch = guard.currentStopEpoch()

        timer.start(TimedControl.DURATION_15_MIN_MS)
        now += TimedControl.DURATION_15_MIN_MS + 1L
        assertTrue(timer.expireIfDue { guard.onPaused() })

        // Even if someone resumes the guard, the in-flight request's entryEpoch is rejected.
        guard.resume()
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, guard.checkRefusal(entryEpoch))
    }

    @Test
    fun revokeControlDisablesManualAndTimedModesAndBumpsStopEpoch() {
        val timer = TimedControl { 1_000L }
        val guard = TouchStopGuard(isMonitoringAvailable = { true })
        var persistedControlEnabled = true

        // Manual mode (no active timer) -> revokeControl disables control and increments stopEpoch.
        val manualEpoch = guard.currentStopEpoch()
        timer.revokeControl {
            persistedControlEnabled = false
            guard.onPaused()
        }
        assertFalse(timer.isActive())
        assertFalse(persistedControlEnabled)
        assertEquals(manualEpoch + 1, guard.currentStopEpoch())
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, guard.checkRefusal(manualEpoch))

        // Timed mode -> revokeControl clears timer, disables control, and increments stopEpoch.
        persistedControlEnabled = true
        timer.start(TimedControl.DURATION_15_MIN_MS)
        val timedEpoch = guard.currentStopEpoch()
        timer.revokeControl {
            persistedControlEnabled = false
            guard.onPaused()
        }
        assertFalse(timer.isActive())
        assertFalse(persistedControlEnabled)
        assertEquals(timedEpoch + 1, guard.currentStopEpoch())
        assertEquals(TouchStopGuard.REASON_USER_TOUCH, guard.checkRefusal(timedEpoch))
    }
}
