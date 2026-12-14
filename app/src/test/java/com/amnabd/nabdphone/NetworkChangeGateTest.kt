package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class NetworkChangeGateTest {
    @Test fun unchangedOrEmptySnapshotDoesNotRestart() {
        val gate = NetworkChangeGate("wifi-snap", minIntervalMs = 10_000L)
        assertFalse(gate.shouldRestart("wifi-snap", 20_000L))
        assertFalse(gate.shouldRestart("", 20_000L))
        assertFalse(gate.shouldRestart("wifi-snap", 50_000L))
    }

    @Test fun changedSnapshotRestartsAndEnforcesMinimumInterval() {
        val gate = NetworkChangeGate("wifi-snap", minIntervalMs = 10_000L)
        assertTrue(gate.shouldRestart("cell-snap", 20_000L))
        // Change inside window is blocked and does NOT consume the new snapshot.
        assertFalse(gate.shouldRestart("wifi-snap-2", 25_000L))
        assertEquals(5_000L, gate.retryAfterMs("wifi-snap-2", 25_000L))
        // Same snapshot after window expires now triggers restart, then unchanged is ignored.
        assertTrue(gate.shouldRestart("wifi-snap-2", 30_000L))
        assertEquals(0L, gate.retryAfterMs("wifi-snap-2", 30_000L))
        assertFalse(gate.shouldRestart("wifi-snap-2", 35_000L))
    }

    @Test fun resetSeedsSnapshotWithoutRestarting() {
        val gate = NetworkChangeGate("old", minIntervalMs = 10_000L)
        gate.reset("current")
        assertFalse(gate.shouldRestart("current", 1_000L))
        assertTrue(gate.shouldRestart("next", 1_000L))
    }
}
