package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

/** E3: only policy preference keys invalidate an in-flight read. */
class WindowRevisionTest {
    @Test fun unrelatedKeysDoNotMoveTheRevision() {
        val r = WindowRevision()
        for (key in listOf("op_log", Prefs.KEY_PAIRING_WRAPPED, Prefs.KEY_PAIRING_ISSUED_AT, Prefs.KEY_PAIRING_FAILURES,
            Prefs.KEY_PAIRING_LOCKOUT_UNTIL, Prefs.KEY_PAIRING_WINDOW_UNTIL, Prefs.KEY_NET_MODE, Prefs.KEY_START_ON_BOOT, "")) {
            r.onPreferenceChanged(key)
        }
        assertEquals(0L, r.get())
    }

    @Test fun guardPauseAndExtraSensitiveKeysMoveTheRevision() {
        val r = WindowRevision()
        r.onPreferenceChanged(Prefs.KEY_GUARD)
        assertEquals(1L, r.get())
        r.onPreferenceChanged(Prefs.KEY_PAUSE)
        assertEquals(2L, r.get())
        r.onPreferenceChanged(Prefs.KEY_EXTRA_SENSITIVE)
        assertEquals(3L, r.get())
    }

    @Test fun clearedPreferencesMoveTheRevision() {
        val r = WindowRevision()
        r.onPreferenceChanged(null)
        assertEquals(1L, r.get())
    }

    @Test fun windowEventsStillMoveTheRevision() {
        val r = WindowRevision()
        r.bump()
        assertEquals(1L, r.get())
    }

    @Test fun policyKeySetIsExactlyTheThreePolicyKeys() {
        assertEquals(setOf(Prefs.KEY_GUARD, Prefs.KEY_PAUSE, Prefs.KEY_EXTRA_SENSITIVE), Prefs.POLICY_KEYS)
    }
}