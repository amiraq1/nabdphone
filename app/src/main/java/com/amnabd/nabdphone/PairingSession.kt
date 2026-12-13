package com.amnabd.nabdphone

import java.security.MessageDigest

/**
 * Pure (Android-free) life cycle of the one active pairing code:
 * valid for [ttlMs] after it was issued, burned by its first successful use,
 * and invalidated explicitly (Revoke All). The Android backend restores a session
 * from the Keystore-wrapped code plus its issue time, calls [check], and persists the
 * outcome (a consumed or invalidated session means the stored code is deleted).
 * Time is injected so tests need no real clock.
 */
class PairingSession(code: String?, private val issuedAtMs: Long, private val ttlMs: Long = TTL_MS) {

    enum class State { NONE, VALID, EXPIRED }

    enum class Result { OK, INVALID, EXPIRED, NONE }

    private var code: String? = code

    /** True once the code was consumed or invalidated (the stored copy must be deleted). */
    var spent: Boolean = false
        private set

    fun state(nowMs: Long): State = when {
        code == null -> State.NONE
        isExpired(nowMs) -> State.EXPIRED
        else -> State.VALID
    }

    /** Milliseconds left while the code is valid, otherwise 0. */
    fun remainingMs(nowMs: Long): Long =
        if (state(nowMs) == State.VALID) (issuedAtMs + ttlMs - nowMs).coerceAtLeast(0L) else 0L

    /**
     * Compares [candidate] in constant time. A correct code burns the session at once,
     * so it can never register a second client. An expired or missing code is reported
     * as such and is never compared. A clock that moved backwards before the issue time
     * counts as expired (fail closed).
     */
    fun check(candidate: String, nowMs: Long): Result {
        val expected = code ?: return Result.NONE
        if (isExpired(nowMs)) return Result.EXPIRED
        val matches = candidate.length == expected.length && MessageDigest.isEqual(
            candidate.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
        if (!matches) return Result.INVALID
        code = null
        spent = true
        return Result.OK
    }

    /** Drops the code (used by Revoke All). */
    fun invalidate() {
        code = null
        spent = true
    }

    private fun isExpired(nowMs: Long): Boolean =
        issuedAtMs <= 0L || nowMs < issuedAtMs || nowMs - issuedAtMs >= ttlMs

    companion object {
        const val TTL_MS = 10 * 60 * 1000L
    }
}
