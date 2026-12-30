package com.amnabd.nabdphone

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Explicit stops (pause, disable, notification / Quick Settings stop, screen lock, expiry,
 * revoke-all) bump the stop epoch so in-flight requests refuse with `control_stopped`, even if
 * control is re-enabled immediately. Real user touch no longer stops control.
 */
class ControlStopEpochTest {
    @Test
    fun bumpInvalidatesCapturedEpochOnly() {
        val tracker = ControlStopEpoch()
        val entry = tracker.current()
        assertNull(tracker.refusalIfChanged(entry))
        assertNull(tracker.refusalIfChanged(null))
        tracker.bump()
        assertEquals(ControlStopEpoch.REASON_CONTROL_STOPPED, tracker.refusalIfChanged(entry))
        assertNull(tracker.refusalIfChanged(tracker.current()))
    }

    @Test
    fun preferencePauseAndDisableBumpEpochEnableDoesNot() {
        val tracker = ControlStopEpoch()
        val start = tracker.current()
        ControlStopEpoch.applyPreferenceChange(Prefs.KEY_CONTROL_ENABLED, paused = false, controlEnabled = true, onStop = { tracker.bump() })
        ControlStopEpoch.applyPreferenceChange(Prefs.KEY_PAUSE, paused = false, controlEnabled = true, onStop = { tracker.bump() })
        assertEquals(start, tracker.current())

        ControlStopEpoch.applyPreferenceChange(Prefs.KEY_PAUSE, paused = true, controlEnabled = true, onStop = { tracker.bump() })
        assertEquals(start + 1, tracker.current())

        ControlStopEpoch.applyPreferenceChange(Prefs.KEY_CONTROL_ENABLED, paused = false, controlEnabled = false, onStop = { tracker.bump() })
        assertEquals(start + 2, tracker.current())

        ControlStopEpoch.applyPreferenceChange(null, paused = false, controlEnabled = true, onStop = { tracker.bump() })
        assertEquals(start + 2, tracker.current())
        ControlStopEpoch.applyPreferenceChange(null, paused = true, controlEnabled = true, onStop = { tracker.bump() })
        assertEquals(start + 3, tracker.current())
    }

    @Test
    fun inFlightWaitRefusesAfterExplicitStopEvenIfControlReEnabled() {
        val tracker = ControlStopEpoch()
        val home = snapshot("com.example.app", uiNode(0), uiNode(1, text = "Home"))
        var sleepCalls = 0
        val driver = object : ControlDriver by FakeDriver(home) {
            override fun sleep(ms: Long) {
                sleepCalls++
                if (sleepCalls == 1) {
                    // Explicit stop (notification button / QS tile / lock / revoke) mid-wait,
                    // then immediate re-enable: the in-flight wait must still refuse.
                    tracker.bump()
                }
            }
        }
        val res = ControlTools.run(
            "phone_wait", JSONObject().put("ms", 3000),
            controlEnv(driver, stopEpochTracker = tracker)
        )
        assertTrue(res.isError)
        assertEquals(ControlStopEpoch.REASON_CONTROL_STOPPED, JSONObject(res.text).getString("reason"))
    }

    @Test
    fun notificationReplyRefusesWhenStopOccursDuringValidation() {
        val tracker = ControlStopEpoch()
        var sent = false
        val res = AndroidBridgeBackend.executeNotificationReply(
            isPaused = { false },
            isScreenLocked = { false },
            controlEnabled = { true },
            stopEpochTracker = tracker,
            validate = {
                tracker.bump()
                null
            },
            approve = { null },
            sendReply = { sent = true; null }
        )
        assertTrue(res.isError)
        assertFalse(sent)
        assertEquals(ControlStopEpoch.REASON_CONTROL_STOPPED, JSONObject(res.text).getString("reason"))
    }

    @Test
    fun notificationReplyRefusesWithoutApproval() {
        var sent = false
        val res = AndroidBridgeBackend.executeNotificationReply(
            isPaused = { false },
            isScreenLocked = { false },
            controlEnabled = { true },
            stopEpochTracker = ControlStopEpoch(),
            validate = { null },
            sendReply = { sent = true; null }
        )
        assertTrue(res.isError)
        assertFalse("sendReply must not run without approval", sent)
        assertEquals("approval_unavailable", JSONObject(res.text).getString("reason"))
    }
}
