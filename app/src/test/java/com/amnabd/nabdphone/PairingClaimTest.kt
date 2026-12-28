package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingClaimTest {
    @Test fun firstClientClaimsAndSameClientMayRetry() {
        val first = PairingClaims.decide(null, "client-a", "session-1")
        assertEquals(PairingClaimDecision.Allow(PairingClaim("client-a", "session-1")), first)
        val claim = (first as PairingClaimDecision.Allow).claim
        assertEquals(PairingClaimDecision.Allow(claim), PairingClaims.decide(claim, "client-a", "session-1"))
    }

    @Test fun secondClientConflictsWithinSameSession() {
        val claim = PairingClaim("client-a", "session-1")
        assertEquals(PairingClaimDecision.Conflict, PairingClaims.decide(claim, "client-b", "session-1"))
    }

    @Test fun leftoverClaimFromOlderSessionDoesNotBlockNewSession() {
        val stale = PairingClaim("client-a", "session-1")
        assertEquals(
            PairingClaimDecision.Allow(PairingClaim("client-b", "session-2")),
            PairingClaims.decide(stale, "client-b", "session-2")
        )
    }

    @Test fun onlyClaimingClientCompletesLiveSession() {
        val claim = PairingClaim("client-a", "session-1")
        assertTrue(PairingClaims.completesSession(claim, "client-a", "session-1"))
        assertFalse(PairingClaims.completesSession(claim, "client-b", "session-1"))
        assertFalse(PairingClaims.completesSession(claim, "client-a", "session-2"))
        assertFalse(PairingClaims.completesSession(claim, "client-a", null))
        assertFalse(PairingClaims.completesSession(null, "client-a", "session-1"))
    }

    private fun gate(
        store: MemoryPairingStateStore = MemoryPairingStateStore(),
        invalidated: () -> Unit = {},
        closed: () -> Unit = {},
        burned: () -> Unit = {}
    ) = PairingGate(store, invalidated, closed, burned)

    @Test fun sessionsOpenedInSameMillisecondAreDistinct() {
        val store = MemoryPairingStateStore()
        val g = gate(store)
        assertTrue(g.openSession(1_000L))
        val first = store.read()!!.sessionId
        assertEquals(PairingCheck.Ok, g.claim("client-a"))
        assertTrue(g.openSession(1_000L))
        assertNotEquals(first, store.read()!!.sessionId)
        assertNull(store.read()!!.claimClientId)
        assertEquals(PairingCheck.Ok, g.claim("client-b"))
        assertEquals(PairingCheck.Conflict, g.claim("client-a"))
    }

    @Test fun claimSurvivesProcessRestart() {
        val store = MemoryPairingStateStore()
        val before = gate(store)
        assertTrue(before.openSession(1_000L))
        assertEquals(PairingCheck.Ok, before.claim("client-a"))
        // Simulated restart: a brand-new gate (new lock, new backend) over the same persisted state.
        val after = gate(store)
        assertEquals(PairingCheck.Conflict, after.claim("client-b"))
        assertEquals(PairingCheck.Ok, after.claim("client-a"))
    }

    @Test fun claimPersistenceFailureRefusesAndLeavesNoClaim() {
        val store = MemoryPairingStateStore()
        val g = gate(store)
        assertTrue(g.openSession(1_000L))
        store.failWrites = true
        assertEquals(PairingCheck.StorageFailed, g.claim("client-a"))
        assertNull(store.read()!!.claimClientId)
        store.failWrites = false
        assertEquals(PairingCheck.Ok, g.claim("client-a"))
        assertEquals(PairingCheck.Conflict, g.claim("client-b"))
    }

    @Test fun openSessionPersistenceFailureFailsClosed() {
        val store = MemoryPairingStateStore()
        var invalidations = 0
        var closes = 0
        var burns = 0
        val g = gate(store, { invalidations++ }, { closes++ }, { burns++ })
        store.failWrites = true
        assertFalse(g.openSession(1_000L))
        assertNull(store.read())
        assertEquals(1, invalidations)
        assertEquals(1, closes)
        assertEquals(1, burns)
        assertEquals(PairingCheck.Expired, g.claim("client-a"))
    }

    @Test fun openSessionInvalidatesPendingCodesAndClearsClaim() {
        val store = MemoryPairingStateStore()
        var invalidations = 0
        val g = gate(store, { invalidations++ })
        assertTrue(g.openSession(1_000L))
        assertEquals(PairingCheck.Ok, g.claim("client-a"))
        assertTrue(g.openSession(2_000L))
        assertEquals(2, invalidations)
        assertNull(store.read()!!.claimClientId)
    }

    @Test fun concurrentClaimsAdmitExactlyOneClient() {
        val store = MemoryPairingStateStore()
        val g = gate(store)
        assertTrue(g.openSession(1_000L))
        val ready = java.util.concurrent.CountDownLatch(2)
        val go = java.util.concurrent.CountDownLatch(1)
        val results = java.util.Collections.synchronizedList(mutableListOf<PairingCheck>())
        val threads = listOf("client-a", "client-b").map { id ->
            Thread {
                ready.countDown(); go.await(); results.add(g.claim(id))
            }.apply { start() }
        }
        ready.await(); go.countDown()
        threads.forEach { it.join(30_000) }
        assertEquals(1, results.count { it == PairingCheck.Ok })
        assertEquals(1, results.count { it == PairingCheck.Conflict })
    }
}
