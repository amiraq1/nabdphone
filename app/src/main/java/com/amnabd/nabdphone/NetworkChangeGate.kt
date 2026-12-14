package com.amnabd.nabdphone

/**
 * Pure guard for network-change tunnel restarts: ignores unchanged AndroidNetwork snapshots
 * and enforces a minimum interval between network-triggered restarts to prevent restart loops.
 */
class NetworkChangeGate(
    initialSnapshot: String = "",
    private val minIntervalMs: Long = 10_000L
) {
    private var lastSnapshot: String = initialSnapshot
    private var lastRestartAtMs: Long = Long.MIN_VALUE / 2

    @Synchronized
    fun reset(snapshot: String) {
        lastSnapshot = snapshot
    }

    @Synchronized
    fun shouldRestart(snapshot: String, nowMs: Long): Boolean {
        if (snapshot.isEmpty() || snapshot == lastSnapshot) return false
        if (nowMs - lastRestartAtMs < minIntervalMs) return false
        lastSnapshot = snapshot
        lastRestartAtMs = nowMs
        return true
    }

    /** Remaining cooldown ms when [snapshot] changed inside [minIntervalMs], else 0. */
    @Synchronized
    fun retryAfterMs(snapshot: String, nowMs: Long): Long {
        if (snapshot.isEmpty() || snapshot == lastSnapshot) return 0L
        val elapsed = nowMs - lastRestartAtMs
        return if (elapsed < minIntervalMs) (minIntervalMs - elapsed).coerceAtLeast(1L) else 0L
    }
}
