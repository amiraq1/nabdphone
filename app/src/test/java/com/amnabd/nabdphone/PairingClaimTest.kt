package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingClaimTest {
    @Test fun firstClientClaimsAndSameClientMayRetry() {
        val first = PairingClaims.decide(null, "client-a", 1_000L)
        assertEquals(PairingClaimDecision.Allow(PairingClaim("client-a", 1_000L)), first)
        val claim = (first as PairingClaimDecision.Allow).claim
        assertEquals(PairingClaimDecision.Allow(claim), PairingClaims.decide(claim, "client-a", 1_000L))
    }

    @Test fun secondClientConflictsWithinSameSession() {
        val claim = PairingClaim("client-a", 1_000L)
        assertEquals(PairingClaimDecision.Conflict, PairingClaims.decide(claim, "client-b", 1_000L))
    }

    @Test fun leftoverClaimFromOlderCodeDoesNotBlockNewSession() {
        val stale = PairingClaim("client-a", 1_000L)
        assertEquals(
            PairingClaimDecision.Allow(PairingClaim("client-b", 2_000L)),
            PairingClaims.decide(stale, "client-b", 2_000L)
        )
    }

    @Test fun onlyClaimingClientCompletesLiveSession() {
        val claim = PairingClaim("client-a", 1_000L)
        assertTrue(PairingClaims.completesSession(claim, "client-a", 1_000L))
        assertFalse(PairingClaims.completesSession(claim, "client-b", 1_000L))
        assertFalse(PairingClaims.completesSession(claim, "client-a", 2_000L))
        assertFalse(PairingClaims.completesSession(null, "client-a", 1_000L))
    }
}
