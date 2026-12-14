package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pins the pairing card behaviour that used to live inline in MainActivity.refreshPairingUi. */
class PairingDisplayTest {
    private val issued = 1_000_000L
    private val valid get() = PairingSession("424242", issued)

    @Test fun validCodeWithOpenWindowShowsCountdown() {
        val m = PairingDisplay.of(valid, windowOpen = true, nowMs = issued + 1_000)
        assertEquals(PairingSession.State.VALID, m.state)
        assertEquals("9:59", m.countdown)
    }

    @Test fun validCodeBehindClosedWindowIsShownAsExpired() {
        val m = PairingDisplay.of(valid, windowOpen = false, nowMs = issued + 1_000)
        assertEquals(PairingSession.State.EXPIRED, m.state)
        assertNull(m.countdown)
    }

    @Test fun noCodeStaysNoneWhetherOrNotTheWindowIsOpen() {
        for (open in listOf(true, false)) {
            val m = PairingDisplay.of(PairingSession(null, 0L), open, issued)
            assertEquals(PairingSession.State.NONE, m.state)
            assertNull(m.countdown)
        }
    }

    @Test fun expiredCodeIsExpiredEvenWithOpenWindow() {
        val m = PairingDisplay.of(valid, windowOpen = true, nowMs = issued + PairingSession.TTL_MS)
        assertEquals(PairingSession.State.EXPIRED, m.state)
        assertNull(m.countdown)
    }

    @Test fun countdownFormat() {
        assertEquals("10:00", PairingDisplay.countdown(PairingSession.TTL_MS))
        assertEquals("0:01", PairingDisplay.countdown(1_999))
        assertEquals("0:00", PairingDisplay.countdown(999))
        assertEquals("0:00", PairingDisplay.countdown(-5))
    }
}
