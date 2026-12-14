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
        lastSnapshot = snapshot
        if (nowMs - lastRestartAtMs < minIntervalMs) return false
        lastRestartAtMs = nowMs
        return true
    }
}
