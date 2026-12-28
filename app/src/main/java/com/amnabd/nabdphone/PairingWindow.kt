package com.amnabd.nabdphone

/** Persistence for the pairing-window deadline (SharedPreferences on Android, memory in tests). */
interface WindowStore {
    fun until(): Long
    /** Synchronous write; false means the deadline was not persisted. */
    fun setUntil(valueMs: Long): Boolean
}

/**
 * The "pairing window": registration (DCR) and the consent page are served only while the
 * user has opened the window by hand, for [DURATION_MS]. It closes by itself on expiry and is
 * closed explicitly after the first successful pairing, on Pause and on Revoke All.
 * Closed is the default, so a freshly installed or restarted app serves no pairing surface.
 */
class PairingWindowController(private val store: WindowStore) {

    /** Returns the deadline, or 0 when it could not be persisted (window must stay closed). */
    fun open(nowMs: Long): Long {
        val until = nowMs + DURATION_MS
        return if (store.setUntil(until)) until else 0L
    }

    fun close(): Boolean = store.setUntil(0L)

    /**
     * Open only while the deadline is in the future AND not further away than one window length
     * (so a clock that jumped backwards or a corrupted value cannot keep it open). Pause wins.
     */
    fun isOpen(nowMs: Long, paused: Boolean = false): Boolean {
        if (paused) return false
        val until = store.until()
        return until > nowMs && until - nowMs <= DURATION_MS
    }

    fun remainingMs(nowMs: Long, paused: Boolean = false): Long =
        if (isOpen(nowMs, paused)) store.until() - nowMs else 0L

    companion object {
        const val DURATION_MS = 10 * 60 * 1000L
    }
}

/** In-memory store, used by tests and by fakes. */
class MemoryWindowStore(private var value: Long = 0L) : WindowStore {
    override fun until(): Long = value
    override fun setUntil(valueMs: Long): Boolean { value = valueMs; return true }
}
