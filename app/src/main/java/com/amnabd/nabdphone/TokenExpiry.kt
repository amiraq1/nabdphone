package com.amnabd.nabdphone

/**
 * Access-token expiry check. Ten minutes (owner decision 2026-12-28, reverting the 1-hour
 * value): a stolen access token stays usable six times shorter. Refresh tokens rotate with
 * reuse detection, and Pause / Revoke All cut access immediately; clients that do not refresh
 * proactively will see a 401 at expiry and must refresh then.
 */
object TokenExpiry {
    const val ACCESS_TTL_MS = 10 * 60 * 1000L // 10 minutes
    fun isExpired(issuedAtMs: Long, nowMs: Long): Boolean = nowMs >= issuedAtMs + ACCESS_TTL_MS
    fun expiresAt(issuedAtMs: Long): Long = issuedAtMs + ACCESS_TTL_MS
}
