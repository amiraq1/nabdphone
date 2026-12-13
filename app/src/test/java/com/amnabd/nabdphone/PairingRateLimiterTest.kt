package com.amnabd.nabdphone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingRateLimiterTest {
    @Test fun lockoutAfterFive() {
        val r = PairingRateLimiter()
        var now = 1000L
        repeat(4) { assertFalse(r.recordFailure(now)) }
        assertFalse(r.isLocked(now))
        assertTrue(r.recordFailure(now))
        assertTrue(r.isLocked(now))
        assertTrue(r.isLocked(now + 60_000))
        assertFalse(r.isLocked(now + 5 * 60 * 1000L + 1))
    }
    @Test fun snapshotRestorePreservesLockout() {
        val r = PairingRateLimiter()
        var now = 1000L
        repeat(5) { r.recordFailure(now) }
        assertTrue(r.isLocked(now))
        val restored = PairingRateLimiter()
        restored.restore(r.failuresSnapshot(), r.lockoutUntilSnapshot())
        assertTrue(restored.isLocked(now))
        assertTrue(restored.isLocked(now + 60_000))
        assertFalse(restored.isLocked(now + 5 * 60 * 1000L + 1))
        // Restored failure counter carries over toward the next lockout.
        val partial = PairingRateLimiter()
        repeat(3) { partial.recordFailure(0L) }
        val restoredPartial = PairingRateLimiter()
        restoredPartial.restore(partial.failuresSnapshot(), partial.lockoutUntilSnapshot())
        assertFalse(restoredPartial.recordFailure(0L))
        assertTrue(restoredPartial.recordFailure(0L))
        assertTrue(restoredPartial.isLocked(0L))
    }
    @Test fun successResets() {
        val r = PairingRateLimiter()
        repeat(4) { r.recordFailure(0L) }
        r.recordSuccess()
        assertFalse(r.isLocked(0L))
        // 4 more failures should not lock
        repeat(4) { r.recordFailure(0L) }
        assertFalse(r.isLocked(0L))
    }
}