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
        // Immediate flap within 10s cooldown is suppressed.
        assertFalse(gate.shouldRestart("wifi-snap", 25_000L))
        // After cooldown, a new change restarts again.
        assertTrue(gate.shouldRestart("cell-snap-2", 30_000L))
    }

    @Test fun resetSeedsSnapshotWithoutRestarting() {
        val gate = NetworkChangeGate("old", minIntervalMs = 10_000L)
        gate.reset("current")
        assertFalse(gate.shouldRestart("current", 1_000L))
        assertTrue(gate.shouldRestart("next", 1_000L))
    }
}
