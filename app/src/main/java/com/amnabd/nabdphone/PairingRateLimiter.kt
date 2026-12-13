package com.amnabd.nabdphone

/**
 * Rate limiter for pairing consent attempts: lockout after 5 failures for 5 minutes.
 * Pure logic; time injected.
 */
class PairingRateLimiter(
    private val maxFailures: Int = 5,
    private val lockoutMs: Long = 5 * 60 * 1000L
) {
    private var failures = 0
    private var lockoutUntil = 0L

    fun isLocked(now: Long): Boolean = now < lockoutUntil

    fun recordFailure(now: Long): Boolean {
        // returns true if now locked out
        failures++
        if (failures >= maxFailures) {
            lockoutUntil = now + lockoutMs
            failures = 0
            return true
        }
        return false
    }

    fun recordSuccess() { failures = 0; lockoutUntil = 0L }

    fun remainingLockoutMs(now: Long): Long = (lockoutUntil - now).coerceAtLeast(0L)

    // Snapshot/restore so the Android backend can persist (non-secret) limiter state
    // across process restarts without changing failure semantics.
    fun failuresSnapshot(): Int = failures
    fun lockoutUntilSnapshot(): Long = lockoutUntil

    fun restore(failures: Int, lockoutUntilMs: Long) {
        this.failures = failures.coerceAtLeast(0)
        this.lockoutUntil = lockoutUntilMs.coerceAtLeast(0L)
    }
}