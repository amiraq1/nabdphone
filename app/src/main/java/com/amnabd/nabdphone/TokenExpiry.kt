package com.amnabd.nabdphone

/**
 * Access-token expiry check. One hour (raised from 10 minutes): several MCP clients do not
 * refresh proactively, so a 10-minute token surfaced as a hard 401 mid-session. Refresh tokens
 * still rotate with reuse detection, and Pause / Revoke All cut access immediately.
 */
object TokenExpiry {
    const val ACCESS_TTL_MS = 60 * 60 * 1000L // 1 hour
    fun isExpired(issuedAtMs: Long, nowMs: Long): Boolean = nowMs >= issuedAtMs + ACCESS_TTL_MS
    fun expiresAt(issuedAtMs: Long): Long = issuedAtMs + ACCESS_TTL_MS
}
