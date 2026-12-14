package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

/** The pairing window is closed by default, lasts 10 minutes, and closes on demand. */
class PairingWindowTest {
    private val t0 = 5_000_000L

    private fun controller() = PairingWindowController(MemoryWindowStore())

    @Test fun closedByDefault() {
        val c = controller()
        assertFalse(c.isOpen(t0))
        assertEquals(0L, c.remainingMs(t0))
    }

    @Test fun opensForExactlyTenMinutes() {
        val c = controller()
        assertEquals(10 * 60 * 1000L, PairingWindowController.DURATION_MS)
        assertEquals(t0 + PairingWindowController.DURATION_MS, c.open(t0))
        assertTrue(c.isOpen(t0))
        assertEquals(PairingWindowController.DURATION_MS, c.remainingMs(t0))
        assertTrue(c.isOpen(t0 + PairingWindowController.DURATION_MS - 1))
        assertFalse(c.isOpen(t0 + PairingWindowController.DURATION_MS))
    }

    @Test fun closeShutsItImmediately() {
        val c = controller()
        c.open(t0)
        c.close()
        assertFalse(c.isOpen(t0 + 1))
    }

    @Test fun pauseKeepsItClosedEvenInsideTheWindow() {
        val c = controller()
        c.open(t0)
        assertFalse(c.isOpen(t0 + 1, paused = true))
        assertEquals(0L, c.remainingMs(t0 + 1, paused = true))
        assertTrue(c.isOpen(t0 + 1, paused = false))
    }

    @Test fun aCorruptOrFarFutureDeadlineIsNotTrusted() {
        val far = PairingWindowController(MemoryWindowStore(t0 + 24 * 60 * 60 * 1000L))
        assertFalse(far.isOpen(t0))
        val negative = PairingWindowController(MemoryWindowStore(-1L))
        assertFalse(negative.isOpen(t0))
    }

    @Test fun clockMovedBackwardsCannotExtendTheWindow() {
        val c = controller()
        c.open(t0)
        // The deadline may never be more than one window length away, so a clock that went back fails closed.
        assertFalse(c.isOpen(t0 - 1))
        assertFalse(c.isOpen(t0 - 60 * 60 * 1000L))
        assertTrue(c.isOpen(t0)) // normal use is unaffected
    }
}
