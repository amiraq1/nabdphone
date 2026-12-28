package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Single-entry-point pause: the flag must be set before the pairing session is
 * cancelled (MCP stops immediately), and resume must never cancel/resurrect a
 * session. Grep guarantee (verified 2026-12-28): the only putBoolean(KEY_PAUSE)
 * writer in app/src/main is AndroidBridgeBackend's PauseController wiring; every
 * path (notification ACTION_PAUSE, MainActivity switch/toggle/resume, control
 * indicator, orb toggle) routes through AndroidBridgeBackend.pause()/resume().
 * The Quick Settings tile is stop-control only and does not write the flag;
 * there is no volume shortcut.
 */
class PauseControllerTest {
    @Test
    fun pauseSetsFlagBeforeCancellingSession() {
        val events = mutableListOf<String>()
        val controller = PauseController(
            writePausedFlag = { events += "flag=$it" },
            cancelPairingSession = { events += "cancel" },
        )
        controller.pause()
        assertEquals(listOf("flag=true", "cancel"), events)
    }

    @Test
    fun resumeOnlyClearsFlag() {
        val events = mutableListOf<String>()
        val controller = PauseController(
            writePausedFlag = { events += "flag=$it" },
            cancelPairingSession = { events += "cancel" },
        )
        controller.resume()
        assertEquals(listOf("flag=false"), events)
    }
}
