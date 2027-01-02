package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class OneTaskAllowManagerTest {
    private var now = 1_000_000L
    private val events = ArrayList<OneTaskAllowEvent>()
    private fun manager() = OneTaskAllowManager(clock = { now }, onEvent = { events.add(it) })

    private val protectedApp = "com.x8bit.bitwarden"

    @Test fun grantActiveAndPermitsByScope() {
        val m = manager()
        val r = m.grant(protectedApp, 3, OneTaskAllowScope.READ_ONLY)
        assertTrue(r is AllowGrantResult.Granted)
        val g = (r as AllowGrantResult.Granted).grant
        assertEquals(protectedApp, g.packageName)
        assertEquals(180_000L, g.durationMs)
        assertEquals(now + 180_000L, g.expiresAtMs)
        assertTrue(m.permitsRead(protectedApp))
        assertFalse(m.permitsControl(protectedApp))
        assertFalse(m.permitsRead("com.other.app"))
        assertEquals(1, events.count { it.eventName == OneTaskAllowManager.EVENT_GRANTED })
        val ev = events.first()
        assertEquals(protectedApp, ev.packageName)
        assertEquals(180_000L, ev.durationMs)
        assertEquals(OneTaskAllowScope.READ_ONLY, ev.scope)
    }

    @Test fun readAndControlPermitsControl() {
        val m = manager()
        m.grant(protectedApp, 2, OneTaskAllowScope.READ_AND_CONTROL)
        assertTrue(m.permitsRead(protectedApp))
        assertTrue(m.permitsControl(protectedApp))
        assertEquals(120_000L, m.current()!!.durationMs)
    }

    @Test fun defaultDurationIsThreeMinutes() {
        val m = manager()
        val r = m.grant(protectedApp) as AllowGrantResult.Granted
        assertEquals(3 * 60_000L, r.grant.durationMs)
    }

    @Test fun expiresByClockWithNoSleep() {
        val m = manager()
        m.grant(protectedApp, 2, OneTaskAllowScope.READ_AND_CONTROL)
        now += 119_999L
        assertTrue(m.permitsRead(protectedApp))
        now += 1L
        assertFalse(m.permitsRead(protectedApp))
        assertFalse(m.permitsControl(protectedApp))
        assertNull(m.current())
        assertEquals(1, events.count { it.eventName == OneTaskAllowManager.EVENT_EXPIRED })
        assertEquals(protectedApp, events.last().packageName)
    }

    @Test fun manualRevokeEndsAllowAndLogs() {
        val m = manager()
        m.grant(protectedApp, 5, OneTaskAllowScope.READ_ONLY)
        assertTrue(m.revoke())
        assertFalse(m.permitsRead(protectedApp))
        assertEquals(1, events.count { it.eventName == OneTaskAllowManager.EVENT_REVOKED })
        assertFalse(m.revoke())
    }

    @Test fun pauseAndBridgeStopRevokeImmediately() {
        val m = manager()
        m.grant(protectedApp, 5, OneTaskAllowScope.READ_AND_CONTROL)
        assertTrue(m.onPause())
        assertFalse(m.permitsRead(protectedApp))
        m.grant(protectedApp, 5, OneTaskAllowScope.READ_AND_CONTROL)
        assertTrue(m.onBridgeStopped())
        assertFalse(m.permitsRead(protectedApp))
        assertEquals(2, events.count { it.eventName == OneTaskAllowManager.EVENT_REVOKED })
    }

    @Test fun clientAccessRevokeCancelsAllow() {
        val m = manager()
        m.grant(protectedApp, 5, OneTaskAllowScope.READ_ONLY)
        assertTrue(m.onClientAccessRevoked())
        assertFalse(m.permitsRead(protectedApp))
        assertEquals(1, events.count { it.eventName == OneTaskAllowManager.EVENT_REVOKED })
    }

    @Test fun selfAppIsAlwaysRefused() {
        val m = manager()
        val r = m.grant(ReadPolicy.SELF_PACKAGE, 3, OneTaskAllowScope.READ_AND_CONTROL)
        assertTrue(r is AllowGrantResult.Refused)
        assertEquals("self_app", (r as AllowGrantResult.Refused).reason)
        assertNull(m.current())
        assertFalse(m.permitsRead(ReadPolicy.SELF_PACKAGE))
        assertFalse(m.permitsControl(ReadPolicy.SELF_PACKAGE))
        assertTrue(events.isEmpty())
    }

    @Test fun criticalSettingsPackagesAreHardBlocked() {
        val m = manager()
        for (pkg in listOf("com.android.settings", "com.android.settings.intelligence", "com.android.systemui")) {
            val r = m.grant(pkg, 3, OneTaskAllowScope.READ_AND_CONTROL)
            assertTrue(pkg, r is AllowGrantResult.Refused)
            assertEquals(pkg, "hard_blocked", (r as AllowGrantResult.Refused).reason)
        }
        assertNull(m.current())
    }

    @Test fun durationAboveFiveMinutesIsClampedToMax() {
        val m = manager()
        val r = m.grant(protectedApp, 60, OneTaskAllowScope.READ_ONLY) as AllowGrantResult.Granted
        assertEquals(OneTaskAllowManager.MAX_TTL_MS, r.grant.durationMs)
        assertEquals(5 * 60_000L, r.grant.durationMs)
        assertEquals(now + OneTaskAllowManager.MAX_TTL_MS, r.grant.expiresAtMs)
        assertEquals(OneTaskAllowManager.MAX_TTL_MS, events.last().durationMs)
        now += OneTaskAllowManager.MAX_TTL_MS
        assertFalse(m.permitsRead(protectedApp))
    }

    @Test fun invalidDurationAndPackageAreRefused() {
        val m = manager()
        assertEquals("invalid_duration", (m.grant(protectedApp, 0) as AllowGrantResult.Refused).reason)
        assertEquals("invalid_duration", (m.grant(protectedApp, 4) as AllowGrantResult.Refused).reason)
        assertEquals("invalid_package", (m.grant("bad package;rm") as AllowGrantResult.Refused).reason)
        assertEquals("invalid_package", (m.grant("", 3) as AllowGrantResult.Refused).reason)
        assertNull(m.current())
    }

    @Test fun newGrantReplacesPreviousOneAndOnlyOnePackageIsActive() {
        val m = manager()
        m.grant(protectedApp, 3, OneTaskAllowScope.READ_AND_CONTROL)
        val second = "com.paypal.android.p2pmobile"
        val r = m.grant(second, 5, OneTaskAllowScope.READ_ONLY) as AllowGrantResult.Granted
        assertEquals(second, r.grant.packageName)
        assertFalse(m.permitsRead(protectedApp))
        assertTrue(m.permitsRead(second))
        assertFalse(m.permitsControl(second))
        assertEquals(1, events.count { it.eventName == OneTaskAllowManager.EVENT_REVOKED })
        assertEquals(2, events.count { it.eventName == OneTaskAllowManager.EVENT_GRANTED })
    }

    @Test fun leavingAllowedAppWithinGraceKeepsAllowThenRevokesAfterGrace() {
        val m = manager()
        m.grant(protectedApp, 5, OneTaskAllowScope.READ_AND_CONTROL)
        m.onForegroundChanged("com.android.launcher")
        now += OneTaskAllowManager.AWAY_GRACE_MS
        assertTrue(m.permitsRead(protectedApp))
        now += 1L
        assertFalse(m.permitsRead(protectedApp))
        assertEquals(1, events.count { it.eventName == OneTaskAllowManager.EVENT_REVOKED })
    }

    @Test fun returningToAllowedAppWithinGraceClearsAwayTimer() {
        val m = manager()
        m.grant(protectedApp, 5, OneTaskAllowScope.READ_ONLY)
        m.onForegroundChanged("com.other.app")
        now += 10_000L
        m.onForegroundChanged(protectedApp)
        now += 10_000L
        assertTrue(m.permitsRead(protectedApp))
        assertNotNull(m.current())
        assertEquals(0, events.count { it.eventName == OneTaskAllowManager.EVENT_REVOKED })
    }

    @Test fun readPolicyIntegratesWithActiveAllow() {
        val m = manager()
        assertEquals(
            "sensitive_app",
            ReadPolicy.refusal(false, true, protectedApp, emptyList())
        )
        assertEquals(
            "sensitive_app_blocked",
            ReadPolicy.refusal(false, true, protectedApp, emptyList(), m)
        )
        m.grant(protectedApp, 3, OneTaskAllowScope.READ_ONLY)
        assertNull(ReadPolicy.refusal(false, true, protectedApp, emptyList(), m))
        // self and paused still win over any allow
        m.grant(protectedApp, 3, OneTaskAllowScope.READ_AND_CONTROL)
        assertEquals("self_app", ReadPolicy.refusal(false, true, ReadPolicy.SELF_PACKAGE, emptyList(), m))
        assertEquals("paused", ReadPolicy.refusal(true, true, protectedApp, emptyList(), m))
        now += 180_000L
        assertEquals("sensitive_app_blocked", ReadPolicy.refusal(false, true, protectedApp, emptyList(), m))
    }

    @Test fun controlPolicyRequiresReadAndControlScope() {
        val m = manager()
        val windows = listOf(WindowModel(WindowPolicy.TYPE_APPLICATION, protectedApp, true, true))
        val scopes = setOf(Scope.READ, Scope.CONTROL)
        assertEquals(
            "sensitive_app",
            ControlPolicy.refusal(false, true, scopes, protectedApp, emptyList(), windows)
        )
        assertEquals(
            "sensitive_app_blocked",
            ControlPolicy.refusal(false, true, scopes, protectedApp, emptyList(), windows, allow = m)
        )
        m.grant(protectedApp, 3, OneTaskAllowScope.READ_ONLY)
        assertEquals(
            "sensitive_app_blocked",
            ControlPolicy.refusal(false, true, scopes, protectedApp, emptyList(), windows, allow = m)
        )
        m.grant(protectedApp, 3, OneTaskAllowScope.READ_AND_CONTROL)
        assertNull(ControlPolicy.refusal(false, true, scopes, protectedApp, emptyList(), windows, allow = m))
        assertEquals("self_app", ControlPolicy.refusal(
            false, true, scopes, ReadPolicy.SELF_PACKAGE, emptyList(), windows, allow = m
        ))
        now += 180_000L
        assertEquals(
            "sensitive_app_blocked",
            ControlPolicy.refusal(false, true, scopes, protectedApp, emptyList(), windows, allow = m)
        )
    }

    @Test fun launchRefusalHonoursReadAndControlAllowOnly() {
        val m = manager()
        assertEquals("sensitive_app", ControlPolicy.launchRefusal(protectedApp, emptyList(), null, null))
        assertEquals("sensitive_app_blocked", ControlPolicy.launchRefusal(protectedApp, emptyList(), m, null))
        m.grant(protectedApp, 3, OneTaskAllowScope.READ_ONLY)
        assertEquals("sensitive_app_blocked", ControlPolicy.launchRefusal(protectedApp, emptyList(), m, null))
        m.grant(protectedApp, 3, OneTaskAllowScope.READ_AND_CONTROL)
        assertNull(ControlPolicy.launchRefusal(protectedApp, emptyList(), m, null))
        assertEquals("self_app", ControlPolicy.launchRefusal(ReadPolicy.SELF_PACKAGE, emptyList(), m, null))
    }

    @Test fun structuredRefusalTextForSensitiveAppBlocked() {
        val text = ToolsDispatcher.refusalText("sensitive_app_blocked")
        assertTrue(text.contains("\"refused\":true"))
        assertTrue(text.contains("\"reason\":\"sensitive_app_blocked\""))
        assertTrue(text.contains("user_action_required"))
        assertTrue(text.contains("ask_user_to_enable_one_task_allow"))
        assertTrue(text.contains("sensitive_app_blocked"))
        // Standard refusals carry code, reason, retryable, and user_action.
        val simple = org.json.JSONObject(ToolsDispatcher.refusalText("self_app"))
        assertTrue(simple.getBoolean("refused"))
        assertEquals("self_app", simple.getString("code"))
        assertEquals("self_app", simple.getString("reason"))
        assertFalse(simple.getBoolean("retryable"))
        assertEquals("ask_user_to_leave_nabdphone", simple.getString("user_action"))

        // Transient errors are marked retryable=true with user_action="none".
        val transientErr = org.json.JSONObject(ToolsDispatcher.refusalText("window_changed"))
        assertEquals("window_changed", transientErr.getString("code"))
        assertTrue(transientErr.getBoolean("retryable"))
        assertEquals("none", transientErr.getString("user_action"))

        // Allowlist refusals include code, reason, retryable=false, and user_action.
        for (r in listOf("app_not_allowlisted", "reply_not_allowlisted")) {
            val obj = org.json.JSONObject(ToolsDispatcher.refusalText(r))
            assertTrue(obj.getBoolean("refused"))
            assertEquals(r, obj.getString("code"))
            assertEquals(r, obj.getString("reason"))
            assertFalse(obj.getBoolean("retryable"))
            assertEquals("ask_user_to_allowlist_app", obj.getString("user_action"))
        }
    }
}
