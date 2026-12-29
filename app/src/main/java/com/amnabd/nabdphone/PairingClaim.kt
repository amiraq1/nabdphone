package com.amnabd.nabdphone

import java.util.UUID

/**
 * The atomic pairing claim: the first client to present the correct pairing code claims the
 * pairing session, identified by a random UUID minted when the window opens (issued-at is kept
 * for expiry only — two sessions opened in the same millisecond are still distinct sessions).
 * Until tokens are issued the code stays alive so that same client can retry a failed token
 * exchange — but no other client may approve with the same code, so one window can never yield
 * two paired clients.
 *
 * Policy: opening a new window («رمز جديد») cancels the previous pairing attempt — every
 * pending authorization code is invalidated and the old claim dies, so a code approved in an
 * older session can never exchange after a newer window opens.
 */
data class PairingClaim(val clientId: String, val sessionId: String)

/** Persisted pairing-session state. A null state means no live session (closed/completed/legacy). */
data class PairingSessionState(
    val sessionId: String,
    val issuedAtMs: Long,
    val claimClientId: String? = null
) {
    val claim: PairingClaim? get() = claimClientId?.let { PairingClaim(it, sessionId) }
}

/**
 * Durable storage for [PairingSessionState]. [write] must be synchronous (SharedPreferences
 * commit() on Android) and report failure: a claim that could not be persisted must not be
 * honoured, or process death would reopen the session to a second client.
 */
interface PairingStateStore {
    fun read(): PairingSessionState?
    fun write(state: PairingSessionState?): Boolean
}

/** In-memory store for tests/fakes; [failWrites] simulates a failed commit(). */
class MemoryPairingStateStore(
    initial: PairingSessionState? = null,
    var failWrites: Boolean = false
) : PairingStateStore {
    private var state: PairingSessionState? = initial
    override fun read(): PairingSessionState? = state
    override fun write(state: PairingSessionState?): Boolean {
        if (failWrites) return false
        this.state = state
        return true
    }
}

sealed interface PairingClaimDecision {
    /** [claim] is the session claim to persist (new, or the existing same-client one). */
    data class Allow(val claim: PairingClaim) : PairingClaimDecision

    /** Another client already claimed this pairing session. */
    object Conflict : PairingClaimDecision
}

object PairingClaims {
    fun decide(existing: PairingClaim?, clientId: String, sessionId: String): PairingClaimDecision = when {
        // No claim yet, or a leftover claim from an older session: this client claims the session.
        existing == null || existing.sessionId != sessionId ->
            PairingClaimDecision.Allow(PairingClaim(clientId, sessionId))
        // Same client retrying inside its own claimed session.
        existing.clientId == clientId -> PairingClaimDecision.Allow(existing)
        else -> PairingClaimDecision.Conflict
    }

    /** True only when [clientId]'s token issuance completes the live claimed session. */
    fun completesSession(existing: PairingClaim?, clientId: String, sessionId: String?): Boolean =
        existing != null && sessionId != null && existing.clientId == clientId && existing.sessionId == sessionId
}

/**
 * Serializes every pairing-state transition behind one lock: claim (read-decide-write),
 * token exchange + session completion, window open/close, pause and revoke. The exchange and
 * the completion (invalidate pending codes, burn the pairing code, close the window) are one
 * critical section, so two concurrent exchanges of two codes issued to the claimed client
 * cannot both succeed — the second finds its code already invalidated.
 *
 * On Android the lock is process-wide (shared across backend instances: the UI creates its
 * own backend to open/close the window while the server thread checks codes and exchanges).
 *
 * Lock ordering: pairing lock first, then the OAuth store lock (exchange persists tokens
 * inside this lock; revoke-all purges under it too). No path takes the store lock and then
 * this one, so the ordering cannot deadlock. Every Pause path (notification, UI switch,
 * control-indicator button) cancels the session through this lock.
 */
class PairingGate(
    private val store: PairingStateStore,
    private val invalidatePendingCodes: () -> Unit,
    private val closeWindow: () -> Unit,
    private val burnCode: () -> Unit = {},
    val lock: Any = Any()
) {
    fun currentState(): PairingSessionState? = synchronized(lock) { store.read() }

    /**
     * Opens a fresh session, cancelling any previous attempt: pending authorization codes are
     * invalidated first, then the new session is persisted. Returns false when persistence
     * fails — the caller must not present the new code as valid; the gate fails closed
     * (state cleared as far as possible, code burned, window closed).
     */
    fun openSession(nowMs: Long, sessionId: String = UUID.randomUUID().toString()): Boolean =
        synchronized(lock) {
            invalidatePendingCodes()
            if (store.write(PairingSessionState(sessionId, nowMs))) {
                true
            } else {
                store.write(null)
                burnCode()
                closeWindow()
                false
            }
        }

    /**
     * Claims the live session for [clientId] after the pairing code itself has been verified.
     * Fail-closed: if the claim cannot be persisted, approval is refused
     * ([PairingCheck.StorageFailed]) and no authorization code may be issued. A same-client
     * retry needs no write — its claim is already durable.
     */
    fun claim(clientId: String): PairingCheck = synchronized(lock) {
        val state = store.read() ?: return@synchronized PairingCheck.Expired
        when (val decision = PairingClaims.decide(state.claim, clientId, state.sessionId)) {
            is PairingClaimDecision.Conflict -> PairingCheck.Conflict
            is PairingClaimDecision.Allow -> {
                if (state.claimClientId == clientId) {
                    PairingCheck.Ok
                } else if (store.write(state.copy(claimClientId = clientId))) {
                    PairingCheck.Ok
                } else {
                    PairingCheck.StorageFailed
                }
            }
        }
    }

    /**
     * Runs the authorization-code [exchange] and, on success for the claiming client,
     * completes the session — atomically, under the same lock as [claim] and [openSession].
     * Before exchanging, the code's bound pairing session ([codePairingSession], read inside
     * the lock) must still be the live session claimed by [clientId]: a code approved in a
     * session that has since been cancelled («رمز جديد», Pause, Revoke All) or never bound
     * to a session is invalidated and refused, so no stale approval can mint tokens.
     */
    fun exchangeAndComplete(
        clientId: String?,
        codePairingSession: () -> String?,
        invalidateCode: () -> Unit,
        exchange: () -> TokenOutcome
    ): TokenOutcome = synchronized(lock) {
        val state = store.read()
        val boundSession = codePairingSession()
        if (state == null || boundSession == null || boundSession != state.sessionId ||
            state.claimClientId == null || state.claimClientId != clientId
        ) {
            invalidateCode()
            return@synchronized TokenOutcome.Failure("invalid_grant", "pairing session cancelled")
        }
        val outcome = exchange()
        if (outcome is TokenOutcome.Success) {
            if (PairingClaims.completesSession(state.claim, outcome.clientId, state.sessionId)) {
                // No authorization code issued during this window may exchange after completion.
                invalidatePendingCodes()
                burnCode()
                store.write(null)
                closeWindow()
            }
        }
        outcome
    }

    /** Ends any live session without completing it (manual close, pause, revoke-all). */
    fun cancelSession(invalidatePending: Boolean = true, burn: Boolean = false) {
        synchronized(lock) {
            if (invalidatePending) invalidatePendingCodes()
            if (burn) burnCode()
            store.write(null)
            closeWindow()
        }
    }

    /** Completes a live session claimed by [clientId] with [sessionId] (used by the daemon channel). */
    fun completeSessionFor(clientId: String, sessionId: String): Boolean = synchronized(lock) {
        val state = store.read() ?: return@synchronized false
        if (state.sessionId != sessionId || state.claimClientId != clientId) return@synchronized false
        if (PairingClaims.completesSession(state.claim, clientId, state.sessionId)) {
            invalidatePendingCodes()
            burnCode()
            store.write(null)
            closeWindow()
            true
        } else {
            false
        }
    }
}
