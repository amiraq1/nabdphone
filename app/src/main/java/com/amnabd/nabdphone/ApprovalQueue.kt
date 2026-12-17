package com.amnabd.nabdphone

import java.util.UUID

data class ApprovalRequest(
    val requestId: String,
    val clientName: String,
    val tool: String,
    val targetApp: String,
    /** Sanitized: control characters removed, length bounded. */
    val summary: String,
    val createdAtMs: Long,
    val expiresAtMs: Long
)

enum class ApprovalOutcome(val reason: String?) {
    APPROVED(null),
    DENIED("approval_denied"),
    TIMEOUT("approval_timeout"),
    CANCELLED("approval_cancelled"),
    USER_TOUCH("user_touch"),
    WINDOW_CHANGED("window_changed")
}

sealed interface Submit {
    data class Queued(val request: ApprovalRequest) : Submit
    /** Too many requests are already waiting for the user; the HTTP layer maps this to 429. */
    object Flood : Submit
}

/**
 * Pending human approvals. Pure and thread-safe; time comes from [clock] so tests control it.
 * Nothing here can approve a request except [decide], which only the on-device UI calls: there is no
 * argument an MCP client can send that reaches it.
 */
class ApprovalQueue(
    private val clock: () -> Long,
    private val ttlMs: Long = 60_000,
    private val maxPending: Int = 1
) {
    private class Entry(val request: ApprovalRequest) { @Volatile var outcome: ApprovalOutcome? = null }

    private val lock = Object()
    private val entries = LinkedHashMap<String, Entry>()

    companion object {
        const val MAX_NAME = 64
        const val MAX_SUMMARY = 200
    }

    fun submit(clientName: String?, tool: String?, targetApp: String?, summary: String?): Submit = synchronized(lock) {
        expireDue()
        if (entries.values.count { it.outcome == null } >= maxPending) return Submit.Flood
        val now = clock()
        val req = ApprovalRequest(
            UUID.randomUUID().toString(),
            OperationLogFormat.clean(clientName, MAX_NAME),
            OperationLogFormat.clean(tool, MAX_NAME),
            OperationLogFormat.clean(targetApp, MAX_NAME),
            OperationLogFormat.clean(summary, MAX_SUMMARY),
            now, now + ttlMs
        )
        entries[req.requestId] = Entry(req)
        Submit.Queued(req)
    }

    /** True while any undecided, unexpired approval request is waiting. */
    fun hasPending(): Boolean = synchronized(lock) {
        expireDue()
        entries.values.any { it.outcome == null }
    }

    /** True while the specific [requestId] is still undecided and unexpired. */
    fun isPending(requestId: String): Boolean = synchronized(lock) {
        expireDue()
        val entry = entries[requestId] ?: return@synchronized false
        entry.outcome == null
    }

    /** Pending (undecided, unexpired) requests, oldest first. */
    fun pending(): List<ApprovalRequest> = synchronized(lock) {
        expireDue()
        entries.values.filter { it.outcome == null }.map { it.request }
    }

    /** Records the user's decision. Returns false when the request is unknown, already decided or expired. */
    fun decide(requestId: String, approve: Boolean): Boolean = synchronized(lock) {
        expireDue()
        val e = entries[requestId] ?: return false
        if (e.outcome != null) return false
        e.outcome = if (approve) ApprovalOutcome.APPROVED else ApprovalOutcome.DENIED
        lock.notifyAll()
        true
    }

    /** Pause, Revoke All or service shutdown: every waiting request ends as cancelled. */
    fun cancelAll(): Int = cancelWith(ApprovalOutcome.CANCELLED)

    /** Real user touch: every waiting request fails closed as user_touch (never approved). */
    fun cancelForUserTouch(): Int = cancelWith(ApprovalOutcome.USER_TOUCH)

    /**
     * Atomically cancels only [requestId] as user_touch if it is still pending.
     * Returns true iff [requestId] existed and was transitioned from pending to USER_TOUCH.
     */
    fun cancelForUserTouch(requestId: String): Boolean = synchronized(lock) {
        expireDue()
        val entry = entries[requestId] ?: return@synchronized false
        if (entry.outcome != null) return@synchronized false
        entry.outcome = ApprovalOutcome.USER_TOUCH
        lock.notifyAll()
        true
    }

    /** Foreground package change or rotation: every waiting request fails closed as window_changed. */
    fun cancelForWindowChange(): Int = cancelWith(ApprovalOutcome.WINDOW_CHANGED)

    private fun cancelWith(outcome: ApprovalOutcome): Int = synchronized(lock) {
        require(outcome != ApprovalOutcome.APPROVED)
        var n = 0
        for (e in entries.values) if (e.outcome == null) { e.outcome = outcome; n++ }
        lock.notifyAll()
        n
    }

    /**
     * Blocks until the request is decided, expires, or [shouldCancel] turns true (checked about every 100 ms).
     * The decided entry is removed. An unknown id counts as cancelled.
     */
    fun await(requestId: String, shouldCancel: () -> Boolean = { false }): ApprovalOutcome {
        synchronized(lock) {
            while (true) {
                expireDue()
                val e = entries[requestId] ?: return ApprovalOutcome.CANCELLED
                if (e.outcome == null && shouldCancel()) e.outcome = ApprovalOutcome.CANCELLED
                e.outcome?.let { entries.remove(requestId); return it }
                lock.wait(100)
            }
        }
    }

    private fun expireDue() {
        val now = clock()
        var changed = false
        for (e in entries.values) {
            if (e.outcome == null && now >= e.request.expiresAtMs) { e.outcome = ApprovalOutcome.TIMEOUT; changed = true }
        }
        if (changed) lock.notifyAll()
        // Keep decided entries only until their waiter collects them; drop long-forgotten ones.
        val it = entries.values.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.outcome != null && now - e.request.expiresAtMs > 120_000) it.remove()
        }
    }
}