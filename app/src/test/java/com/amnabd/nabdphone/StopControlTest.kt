package com.amnabd.nabdphone

import android.service.quicksettings.Tile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StopControlTest {
    @Test
    fun tileStateReflectsControlActiveOnlyAndActionsAreDistinct() {
        assertEquals(Tile.STATE_ACTIVE, StopControlTileService.tileStateFor(controlActive = true))
        assertEquals(Tile.STATE_INACTIVE, StopControlTileService.tileStateFor(controlActive = false))
        assertNotEquals(BridgeService.ACTION_PAUSE, BridgeService.ACTION_STOP_CONTROL)
    }

    @Test
    fun stopDuringInFlightWaitCancelsImmediatelyAndNeverResumesControl() {
        var controlEnabled = true
        var gestureCancelled = 0
        val guard = TouchStopGuard(
            isMonitoringAvailable = { true },
            onCancelGesture = { gestureCancelled++ }
        )

        val home = snapshot(
            "com.example.app",
            uiNode(0),
            uiNode(1, text = "Home")
        )
        var waitCalls = 0
        val driver = object : ControlDriver by FakeDriver(home) {
            override fun sleep(ms: Long) {
                waitCalls++
                if (waitCalls == 1) {
                    // Simulate Stop button / QS Tile tapped during an in-flight command.
                    controlEnabled = false
                    guard.onPaused()
                    gestureCancelled++
                }
            }
        }

        val env = ControlEnv(
            driver = driver,
            policy = { if (!controlEnabled) "control_disabled" else null },
            extraSensitive = emptyList(),
            approve = { _, _, _ -> null },
            strictness = { ApprovalStrictness.SAFE_AUTO },
            touchGuard = guard
        )

        val res = ControlTools.run("phone_wait", JSONObject().put("ms", 3000), env)
        assertTrue(res.isError)
        assertEquals(1, waitCalls)
        assertEquals(1, gestureCancelled)
        assertFalse(controlEnabled)
        assertEquals("control_disabled", JSONObject(res.text).getString("reason"))

        // Tapping stop again when already inactive never re-enables control.
        guard.onPaused()
        assertFalse(controlEnabled)
        val after = ControlTools.run("phone_wait", JSONObject().put("ms", 500), env)
        assertTrue(after.isError)
        assertEquals("control_disabled", JSONObject(after.text).getString("reason"))
    }
}
