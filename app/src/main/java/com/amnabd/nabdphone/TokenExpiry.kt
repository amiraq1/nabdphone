package com.amnabd.nabdphone

/** Short-lived access token expiry check. */
object TokenExpiry {
    const val ACCESS_TTL_MS = 10 * 60 * 1000L // 10 minutes
    fun isExpired(issuedAtMs: Long, nowMs: Long): Boolean = nowMs >= issuedAtMs + ACCESS_TTL_MS
    fun expiresAt(issuedAtMs: Long): Long = issuedAtMs + ACCESS_TTL_MS
}