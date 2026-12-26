package com.amnabd.nabdphone

/**
 * The atomic pairing claim: the first client to present the correct pairing code claims the
 * pairing session, bound to that code's issued-at instant. Until tokens are issued the code
 * stays alive so that same client can retry a failed token exchange — but no other client may
 * approve with the same code, so one window can never yield two paired clients. A token issued
 * to a client whose claim does not match the live session (stale/older pairing) must not burn
 * a newer window's code.
 */
data class PairingClaim(val clientId: String, val issuedAtMs: Long)

sealed interface PairingClaimDecision {
    /** [claim] is the session claim to persist (new, or the existing same-client one). */
    data class Allow(val claim: PairingClaim) : PairingClaimDecision

    /** Another client already claimed this pairing session. */
    object Conflict : PairingClaimDecision
}

object PairingClaims {
    fun decide(existing: PairingClaim?, clientId: String, issuedAtMs: Long): PairingClaimDecision = when {
        // No claim yet, or a leftover claim from an older code: this client claims the session.
        existing == null || existing.issuedAtMs != issuedAtMs ->
            PairingClaimDecision.Allow(PairingClaim(clientId, issuedAtMs))
        // Same client retrying inside its own claimed session.
        existing.clientId == clientId -> PairingClaimDecision.Allow(existing)
        else -> PairingClaimDecision.Conflict
    }

    /** True only when [clientId]'s token issuance completes the live claimed session. */
    fun completesSession(existing: PairingClaim?, clientId: String, issuedAtMs: Long): Boolean =
        existing != null && existing.clientId == clientId && existing.issuedAtMs == issuedAtMs
}
