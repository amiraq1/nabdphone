package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class TunnelStateMachineTest {
    private fun machine(mode: NetMode = NetMode.FUNNEL) = TunnelStateMachine(mode)

    @Test fun startsStopped() {
        assertEquals(TunnelState.Stopped, machine().state)
    }

    @Test fun parsesTheNormalSequence() {
        val m = machine()
        assertEquals(TunnelState.Starting, m.onLine("""{"event":"starting"}"""))
        val auth = m.onLine("""{"event":"auth_required","authUrl":"https://login.tailscale.com/a/abc123"}""")
        assertEquals(TunnelState.AuthRequired("https://login.tailscale.com/a/abc123"), auth)
        val ready = m.onLine("""{"event":"ready","fqdn":"Phone.Tail1234.ts.net.","mode":"funnel"}""")
        assertEquals(TunnelState.Ready("phone.tail1234.ts.net", NetMode.FUNNEL), ready)
        assertEquals(TunnelState.Stopped, m.onLine("""{"event":"stopped"}"""))
    }

    @Test fun repeatedIdenticalEventsDoNotReportChanges() {
        val m = machine()
        assertNotNull(m.onLine("""{"event":"starting"}"""))
        assertNull(m.onLine("""{"event":"starting"}"""))
    }

    @Test fun errorCodesSplitIntoFatalAndRetryable() {
        for (code in listOf("bad_config", "auth_failed", "state_dir_unwritable", "authkey_unreadable")) {
            assertEquals(TunnelState.Failed(code, true), machine().onLine("""{"event":"error","code":"$code"}"""))
        }
        for (code in listOf("network", "network_setup", "listen_failed", "funnel_disabled", "https_disabled", "internal")) {
            assertEquals(TunnelState.Failed(code, false), machine().onLine("""{"event":"error","code":"$code"}"""))
        }
        // An unknown code never reaches the UI verbatim.
        assertEquals(TunnelState.Failed("internal", false), machine().onLine("""{"event":"error","code":"<script>"}"""))
    }

    @Test fun errorDetailIsParsedRedactedAndBounded() {
        val m = machine()
        val state = m.onLine(
            """{"event":"error","code":"network_setup","detail":"route ip+net: netlinkrib: permission denied tskey-auth-ABCDEF token=topsecret"}"""
        ) as TunnelState.Failed
        assertEquals("network_setup", state.code)
        assertFalse(state.fatal)
        assertTrue(state.detail, state.detail.contains("netlinkrib: permission denied"))
        assertFalse(state.detail, state.detail.contains("tskey"))
        assertFalse(state.detail, state.detail.contains("topsecret"))

        val long = machine().onLine(
            """{"event":"error","code":"network","detail":"${"x".repeat(1000)}"}"""
        ) as TunnelState.Failed
        assertTrue(long.detail.length <= 303)
        assertTrue(long.detail.endsWith("..."))
    }

    @Test fun processExitKeepsRetryableFailureDetail() {
        val m = machine()
        val failure = m.onLine("""{"event":"error","code":"network_setup","detail":"netlinkrib: permission denied"}""")
        assertEquals(failure, m.onProcessExit())
        assertEquals("network_setup", (m.state as TunnelState.Failed).code)
    }

    @Test fun androidNetworkSnapshotFormat() {
        val raw = AndroidNetwork.format(
            "rmnet0",
            listOf(AndroidNetwork.Address("10.20.30.40", 24), AndroidNetwork.Address("fd00::5", 64))
        )
        val obj = org.json.JSONObject(raw)
        assertEquals("rmnet0", obj.getString("default"))
        val iface = obj.getJSONArray("interfaces").getJSONObject(0)
        assertEquals("rmnet0", iface.getString("name"))
        val addrs = iface.getJSONArray("addresses")
        assertEquals(2, addrs.length())
        assertEquals("10.20.30.40/24", addrs.getString(0))
        assertEquals("", AndroidNetwork.format("", listOf(AndroidNetwork.Address("10.0.0.1", 24))))
        assertEquals("", AndroidNetwork.format("wlan0", emptyList()))
    }

    @Test fun malformedLinesAreIgnoredWithoutThrowing() {
        val m = machine()
        m.onLine("""{"event":"starting"}""")
        val junk = listOf(
            "", "   ", "not json", "{", "[]", "null", """{"event":42}""", """{"event":"launch-missiles"}""",
            """{"event":"ready"}""", """{"event":"ready","fqdn":"evil.example.com","mode":"funnel"}""",
            """{"event":"ready","fqdn":"phone.tail1234.ts.net","mode":"local"}""",
            """{"event":"ready","fqdn":"phone.tail1234.ts.net.evil.com","mode":"funnel"}""",
            """{"event":"auth_required","authUrl":"javascript:alert(1)"}""",
            """{"event":"auth_required","authUrl":"http://login.tailscale.com/a/x"}""",
            """{"event":"auth_required","authUrl":"https://evil.example/login.tailscale.com"}""",
            """{"event":"auth_required","authUrl":"https://login.tailscale.com.evil.example/a"}""",
            "x".repeat(10_000)
        )
        for (line in junk) assertNull(line.take(40), m.onLine(line))
        assertEquals(TunnelState.Starting, m.state)
        assertEquals(junk.size, m.ignoredLines)
        // ...and the supervisor can still read good lines afterwards.
        assertNotNull(m.onLine("""{"event":"ready","fqdn":"phone.tail1234.ts.net","mode":"funnel"}"""))
    }

    @Test fun readyForTheWrongModeIsAFatalMismatch() {
        val m = machine(NetMode.TAILNET)
        assertEquals(
            TunnelState.Failed("mode_mismatch", true),
            m.onLine("""{"event":"ready","fqdn":"phone.tail1234.ts.net","mode":"funnel"}""")
        )
    }

    @Test fun aFatalFailureIsNotClearedByATrailingStopped() {
        val m = machine()
        m.onLine("""{"event":"error","code":"auth_failed"}""")
        assertNull(m.onLine("""{"event":"stopped"}"""))
        assertEquals(TunnelState.Failed("auth_failed", true), m.onProcessExit())
    }

    @Test fun processExitWithoutAnErrorIsRetryable() {
        val m = machine()
        m.onLine("""{"event":"ready","fqdn":"phone.tail1234.ts.net","mode":"funnel"}""")
        assertEquals(TunnelState.Failed("exited", false), m.onProcessExit())
    }

    @Test fun hostnameValidation() {
        for (ok in listOf("nabdphone", "a", "my-phone-1", "a1")) assertTrue(ok, NetMode.isValidHostname(ok))
        for (bad in listOf("", "Nabd", "my_phone", "-a", "a-", "a.b", "a b", "ü", "a".repeat(64), "نبض")) {
            assertFalse(bad, NetMode.isValidHostname(bad))
        }
    }

    @Test fun fqdnValidation() {
        assertTrue(TunnelStateMachine.isValidFqdn("phone.tail1234.ts.net"))
        assertTrue(TunnelStateMachine.isValidFqdn("a.b.ts.net"))
        for (bad in listOf("ts.net", "phone.example.com", "phone.ts.net.evil.com", "pho ne.ts.net", "PHONE.ts.net", "-a.b.ts.net", "a..ts.net", "")) {
            assertFalse(bad, TunnelStateMachine.isValidFqdn(bad))
        }
    }

    @Test fun restartBackoffDoublesAndCaps() {
        assertEquals(2_000L, RestartPolicy.delayMs(0))
        assertEquals(4_000L, RestartPolicy.delayMs(1))
        assertEquals(8_000L, RestartPolicy.delayMs(2))
        assertEquals(16_000L, RestartPolicy.delayMs(3))
        assertEquals(32_000L, RestartPolicy.delayMs(4))
        assertEquals(60_000L, RestartPolicy.delayMs(5))
        assertEquals(60_000L, RestartPolicy.delayMs(50))
        assertEquals(2_000L, RestartPolicy.delayMs(-1))
    }

    @Test fun unknownNetModeFallsBackToLocalOnly() {
        assertEquals(NetMode.LOCAL_ONLY, NetMode.parse(null))
        assertEquals(NetMode.LOCAL_ONLY, NetMode.parse("public"))
        assertEquals(NetMode.TAILNET, NetMode.parse("tailnet"))
        assertEquals(NetMode.FUNNEL, NetMode.parse("funnel"))
        assertFalse(NetMode.LOCAL_ONLY.external)
    }

    @Test fun notificationStatusFollowsModeTunnelAndPause() {
        val ready = TunnelState.Ready("p.t.ts.net", NetMode.FUNNEL)
        assertEquals(BridgeStatus.PAUSED, BridgeStatus.of(true, NetMode.FUNNEL, ready))
        assertEquals(BridgeStatus.LOCAL, BridgeStatus.of(false, NetMode.LOCAL_ONLY, ready))
        assertEquals(BridgeStatus.FUNNEL, BridgeStatus.of(false, NetMode.FUNNEL, ready))
        assertEquals(BridgeStatus.TAILNET, BridgeStatus.of(false, NetMode.TAILNET, TunnelState.Ready("p.t.ts.net", NetMode.TAILNET)))
        assertEquals(BridgeStatus.AUTH_REQUIRED, BridgeStatus.of(false, NetMode.TAILNET, TunnelState.AuthRequired("https://login.tailscale.com/a/x")))
        assertEquals(BridgeStatus.TUNNEL_FAILED, BridgeStatus.of(false, NetMode.TAILNET, TunnelState.Failed("network", false)))
        assertEquals(BridgeStatus.TUNNEL_STARTING, BridgeStatus.of(false, NetMode.TAILNET, TunnelState.Stopped))
    }
}
