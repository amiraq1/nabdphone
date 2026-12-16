package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BgDisplayFoundationsTest {

    @Test
    fun apiLevelCheck_requiresApi30PlusAndForcesUnsupportedState() {
        assertFalse(BgDisplayStateMachine.isSupportedSdk(28))
        assertFalse(BgDisplayStateMachine.isSupportedSdk(29))
        assertTrue(BgDisplayStateMachine.isSupportedSdk(30))
        assertTrue(BgDisplayStateMachine.isSupportedSdk(36))

        val sm = BgDisplayStateMachine(initialEnabled = true, initialPaired = true, supported = false)
        assertEquals(BgDisplayStatus.UNSUPPORTED, sm.snapshot().status)
        assertFalse(sm.snapshot().supported)
        assertFalse(sm.snapshot().enabled)

        // All transitions must remain UNSUPPORTED and never enable.
        assertEquals(BgDisplayStatus.UNSUPPORTED, sm.setEnabled(true).status)
        assertEquals(BgDisplayStatus.UNSUPPORTED, sm.onPairingStarted().status)
        assertEquals(BgDisplayStatus.UNSUPPORTED, sm.onConnected(true).status)
        assertFalse(sm.snapshot().enabled)
    }

    @Test
    fun stateMachine_toggleOff_isNoOpForAllTransitions() {
        val sm = BgDisplayStateMachine(initialEnabled = false, initialPaired = false)
        assertEquals(BgDisplayStatus.UNPAIRED, sm.snapshot().status)
        assertFalse(sm.snapshot().enabled)

        assertEquals(BgDisplayStatus.UNPAIRED, sm.onPairingStarted().status)
        assertEquals(BgDisplayStatus.UNPAIRED, sm.onPairingSucceeded().status)
        assertEquals(BgDisplayStatus.UNPAIRED, sm.onConnected(true).status)
        assertEquals(BgDisplayStatus.UNPAIRED, sm.onWifiMissing().status)
        assertEquals(BgDisplayStatus.UNPAIRED, sm.onHelperDown().status)
        assertEquals(BgDisplayStatus.UNPAIRED, sm.onReconnectFailed(BgDisplayError.MDNS_TIMEOUT).status)
        assertFalse(sm.snapshot().helperAlive)
    }

    @Test
    fun stateMachine_fullLifecycleRecoveryAndErrors() {
        val sm = BgDisplayStateMachine(initialEnabled = false, initialPaired = false)
        sm.setEnabled(true)
        assertEquals(BgDisplayStatus.UNPAIRED, sm.snapshot().status)

        assertEquals(BgDisplayStatus.PAIRING, sm.onPairingStarted().status)
        val wrongCode = sm.onPairingFailed(BgDisplayError.WRONG_CODE_OR_PAIRING_FAILED)
        assertEquals(BgDisplayStatus.ERROR, wrongCode.status)
        assertEquals(BgDisplayError.WRONG_CODE_OR_PAIRING_FAILED, wrongCode.error)

        assertEquals(BgDisplayStatus.PAIRED, sm.onPairingSucceeded().status)

        val connected = sm.onConnected(helperRunning = true)
        assertEquals(BgDisplayStatus.CONNECTED, connected.status)
        assertTrue(connected.helperAlive)
        assertEquals(0, connected.reconnectAttempt)

        val down = sm.onHelperDown()
        assertEquals(BgDisplayStatus.HELPER_DOWN, down.status)
        assertFalse(down.helperAlive)

        val err1 = sm.onReconnectFailed(BgDisplayError.MDNS_TIMEOUT)
        assertEquals(BgDisplayStatus.ERROR, err1.status)
        assertEquals(BgDisplayError.MDNS_TIMEOUT, err1.error)
        assertEquals(1, err1.reconnectAttempt)

        // WIFI_REQUIRED recovers to CONNECTED without app restart when Wi-Fi returns.
        assertEquals(BgDisplayStatus.WIFI_REQUIRED, sm.onWifiMissing().status)
        val recovered = sm.onConnected(helperRunning = true)
        assertEquals(BgDisplayStatus.CONNECTED, recovered.status)
        assertEquals(0, recovered.reconnectAttempt)
        assertEquals(BgDisplayError.NONE, recovered.error)

        // Disabling resets helper state while remembering paired state until unpaired.
        val disabled = sm.setEnabled(false)
        assertFalse(disabled.enabled)
        assertFalse(disabled.helperAlive)
        assertEquals(BgDisplayStatus.PAIRED, disabled.status)

        assertEquals(BgDisplayStatus.UNPAIRED, sm.onUnpaired().status)
    }

    @Test
    fun reconnectBackoff_isExponentialAndCappedAt30s() {
        assertEquals(1000L, BgDisplayStateMachine.nextBackoffMs(0))
        assertEquals(2000L, BgDisplayStateMachine.nextBackoffMs(1))
        assertEquals(4000L, BgDisplayStateMachine.nextBackoffMs(2))
        assertEquals(8000L, BgDisplayStateMachine.nextBackoffMs(3))
        assertEquals(16000L, BgDisplayStateMachine.nextBackoffMs(4))
        assertEquals(30000L, BgDisplayStateMachine.nextBackoffMs(5))
        assertEquals(30000L, BgDisplayStateMachine.nextBackoffMs(99))
    }

    @Test
    fun dexHashVerification_acceptsExactMatchAndRefusesCorruptOrMalformed() {
        val bytes = "dex-payload-v1".toByteArray()
        val expected = BgDisplayIntegrity.sha256Hex(bytes)
        assertTrue(
            BgDisplayIntegrity.verifyDeviceSha256(
                expected,
                "$expected  /data/local/tmp/nabd_bg_display_helper.dex\n",
            ),
        )

        val corrupt = bytes.clone().apply { this[0] = (this[0].toInt() xor 0x01).toByte() }
        val corruptHex = BgDisplayIntegrity.sha256Hex(corrupt)
        assertFalse(
            BgDisplayIntegrity.verifyDeviceSha256(
                expected,
                "$corruptHex  /data/local/tmp/nabd_bg_display_helper.dex",
            ),
        )

        assertFalse(BgDisplayIntegrity.verifyDeviceSha256(expected, null))
        assertFalse(BgDisplayIntegrity.verifyDeviceSha256(expected, ""))
        assertFalse(BgDisplayIntegrity.verifyDeviceSha256(expected, "sha256sum: No such file"))
        assertFalse(BgDisplayIntegrity.verifyDeviceSha256("not-a-sha", expected))
    }

    @Test
    fun tokenComparison_constantTimeRefusesWrongEmptyOrPrefix() {
        assertTrue(BgDisplayIntegrity.constantTimeEquals("tok_abc123", "tok_abc123"))
        assertFalse(BgDisplayIntegrity.constantTimeEquals("tok_abc123", ""))
        assertFalse(BgDisplayIntegrity.constantTimeEquals("tok_abc123", "tok_abc12"))
        assertFalse(BgDisplayIntegrity.constantTimeEquals("tok_abc123", "tok_abc124"))
    }

    @Test
    fun helperCommandSurface_allowsOnlyPhase1FixedCommandsWithBounds() {
        assertTrue(BgDisplayIntegrity.isAllowedHelperCommand("PING"))
        assertTrue(BgDisplayIntegrity.isAllowedHelperCommand("VERSION"))
        assertTrue(BgDisplayIntegrity.isAllowedHelperCommand("CREATE 1220 2712 480"))
        assertTrue(BgDisplayIntegrity.isAllowedHelperCommand("RELEASE"))
        assertTrue(BgDisplayIntegrity.isAllowedHelperCommand("STATUS"))

        // Out-of-bounds, Phase 2, generic shell, or injection attempts must be refused
        assertFalse(BgDisplayIntegrity.isAllowedHelperCommand("CREATE 0 2712 480"))
        assertFalse(BgDisplayIntegrity.isAllowedHelperCommand("CREATE 8193 2712 480"))
        assertFalse(BgDisplayIntegrity.isAllowedHelperCommand("CREATE 1220 2712 71"))
        assertFalse(BgDisplayIntegrity.isAllowedHelperCommand("CREATE 1220 2712 1201"))
        assertFalse(BgDisplayIntegrity.isAllowedHelperCommand("LAUNCH 60 com.android.settings"))
        assertFalse(BgDisplayIntegrity.isAllowedHelperCommand("FRAME"))
        assertFalse(BgDisplayIntegrity.isAllowedHelperCommand("INPUT 60 tap 1 2"))
        assertFalse(BgDisplayIntegrity.isAllowedHelperCommand("SHELL id"))
        assertFalse(BgDisplayIntegrity.isAllowedHelperCommand("PING\nSHELL id"))
        assertFalse(BgDisplayIntegrity.isAllowedHelperCommand(""))
    }

    @Test
    fun oneTaskAllow_cannotGrantSelfOrBackgroundDisplayConsent() {
        val mgr = OneTaskAllowManager()
        val res = mgr.grant("com.amnabd.nabdphone", 3, OneTaskAllowScope.READ_AND_CONTROL)
        assertTrue(res is AllowGrantResult.Refused)
        assertEquals(10, Prefs.DEFAULT_BG_DISPLAY_IDLE_TIMEOUT_MIN)
        assertEquals("bg_display_enabled", Prefs.KEY_BG_DISPLAY_ENABLED)
    }
}
