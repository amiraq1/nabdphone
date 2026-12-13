package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

/** F-02: TTL, single use and invalidation of the pairing code (injected clock). */
class PairingSessionTest {
    private val issued = 1_000_000L
    private val ttl = PairingSession.TTL_MS

    private fun session() = PairingSession("424242", issued)

    @Test fun ttlIsTenMinutes() {
        assertEquals(10 * 60 * 1000L, PairingSession.TTL_MS)
    }

    @Test fun validUntilTheLastMillisecondBeforeTtl() {
        val s = session()
        assertEquals(PairingSession.State.VALID, s.state(issued))
        assertEquals(PairingSession.State.VALID, s.state(issued + ttl - 1))
        assertEquals(ttl, s.remainingMs(issued))
        assertEquals(1L, s.remainingMs(issued + ttl - 1))
    }

    @Test fun expiresAtTenMinutesAndRefusesTheCorrectCode() {
        val s = session()
        assertEquals(PairingSession.State.EXPIRED, s.state(issued + ttl))
        assertEquals(0L, s.remainingMs(issued + ttl))
        assertEquals(PairingSession.Result.EXPIRED, s.check("424242", issued + ttl))
        assertFalse(s.spent)
    }

    @Test fun firstSuccessfulUseBurnsTheCode() {
        val s = session()
        assertEquals(PairingSession.Result.OK, s.check("424242", issued + 1000))
        assertTrue(s.spent)
        assertEquals(PairingSession.State.NONE, s.state(issued + 2000))
        // A second client cannot reuse it, not even with the right digits.
        assertEquals(PairingSession.Result.NONE, s.check("424242", issued + 2000))
    }

    @Test fun wrongGuessDoesNotBurnTheCode() {
        val s = session()
        assertEquals(PairingSession.Result.INVALID, s.check("000000", issued + 1))
        assertEquals(PairingSession.Result.INVALID, s.check("42424", issued + 1))
        assertEquals(PairingSession.Result.INVALID, s.check("4242420", issued + 1))
        assertFalse(s.spent)
        assertEquals(PairingSession.Result.OK, s.check("424242", issued + 2))
    }

    @Test fun invalidateKillsTheCodeLikeRevokeAll() {
        val s = session()
        s.invalidate()
        assertTrue(s.spent)
        assertEquals(PairingSession.Result.NONE, s.check("424242", issued + 1))
        assertEquals(PairingSession.State.NONE, s.state(issued + 1))
    }

    @Test fun missingCodeIsNone() {
        val s = PairingSession(null, 0L)
        assertEquals(PairingSession.Result.NONE, s.check("424242", issued))
        assertEquals(PairingSession.State.NONE, s.state(issued))
    }

    @Test fun legacyCodeWithoutIssueTimeIsTreatedAsExpired() {
        val s = PairingSession("424242", 0L)
        assertEquals(PairingSession.State.EXPIRED, s.state(issued))
        assertEquals(PairingSession.Result.EXPIRED, s.check("424242", issued))
    }

    @Test fun clockMovedBackwardsFailsClosed() {
        val s = session()
        assertEquals(PairingSession.Result.EXPIRED, s.check("424242", issued - 1))
    }
}
