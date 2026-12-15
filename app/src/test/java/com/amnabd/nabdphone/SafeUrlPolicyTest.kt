package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class SafeUrlPolicyTest {
    private val publicIp = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
    private fun allowed(u: String) = SafeUrlPolicy.check(u) { listOf(publicIp) } is SafeUrlPolicy.Result.Allowed
    private fun reason(u: String?) = (SafeUrlPolicy.check(u) { listOf(publicIp) } as SafeUrlPolicy.Result.Denied).reason

    @Test fun acceptsPlainHttps() {
        assertTrue(allowed("https://example.com"))
        assertTrue(allowed("https://example.com/a/b?q=1#x"))
        assertTrue(allowed("https://sub.example.co.uk:8443/path"))
        assertTrue(allowed("https://cafe1.de/"))
        assertTrue(allowed("https://مثال.com/"))
    }

    @Test fun rejectsLoopbackAndLocalHosts() {
        for (u in listOf(
            "http://127.0.0.1:8765/mcp", "https://127.0.0.1/", "https://127.1.2.3/", "http://[::1]/", "https://[::1]:8765/",
            "https://localhost/", "https://LOCALHOST./", "https://foo.localhost/", "https://0.0.0.0/",
            "https://[::ffff:127.0.0.1]/", "https://printer.local/"
        )) assertFalse(u, allowed(u))
    }

    @Test fun rejectsPrivateAndLinkLocalLiterals() {
        for (u in listOf(
            "https://10.0.0.1/", "https://192.168.1.1/", "https://172.16.5.5/", "https://169.254.169.254/",
            "https://100.64.0.1/", "https://[fe80::1]/", "https://[fd00::1]/"
        )) assertFalse(u, allowed(u))
    }

    @Test fun rejectsObfuscatedLoopback() {
        for (u in listOf("https://2130706433/", "https://0x7f.0.0.1/", "https://017700000001/", "https://127.1/", "https://0177.0.0.1/"))
            assertFalse(u, allowed(u))
    }

    @Test fun rejectsEverySchemeButHttps() {
        for (u in listOf(
            "http://example.com", "javascript:alert(1)", "file:///sdcard/x", "content://contacts/people",
            "intent://scan/#Intent;scheme=zxing;end", "tel:+9647700000000", "sms:+9647700000000", "data:text/html,<b>x</b>",
            "ftp://example.com", "market://details?id=x", "HTTP://example.com"
        )) assertFalse(u, allowed(u))
        assertEquals("scheme_not_allowed", reason("javascript:alert(1)"))
        assertEquals("scheme_not_allowed", reason("http://example.com"))
    }

    @Test fun httpIsAllowedOnlyWhenAskedFor() {
        assertTrue(SafeUrlPolicy.check("http://example.com", allowHttp = true) { listOf(publicIp) } is SafeUrlPolicy.Result.Allowed)
        assertTrue(SafeUrlPolicy.check("http://127.0.0.1/", allowHttp = true) { listOf(publicIp) } is SafeUrlPolicy.Result.Denied)
    }

    @Test fun rejectsCredentialsAndMalformedInput() {
        assertEquals("credentials_in_url", reason("https://user:pw@example.com/"))
        assertEquals("credentials_in_url", reason("https://example.com@127.0.0.1/"))
        for (u in listOf(null, "", "   ", "not a url", "https://", "https:///x", "https://exa mple.com", "https://example.com/\u0000", "https://a.com/" + "x".repeat(3000)))
            assertFalse(u.toString(), allowed(u.orEmpty()))
    }

    @Test fun dnsResolutionAllowsPublicAndRefusesPrivateLoopbackMixedOrFailure() {
        assertTrue(SafeUrlPolicy.check("https://example.com/") { listOf(publicIp) } is SafeUrlPolicy.Result.Allowed)

        val blockedIps = listOf(
            InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
            InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1)),
            InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 1)),
            InetAddress.getByAddress(byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())),
            InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0)),
            InetAddress.getByName("::1"),
            InetAddress.getByName("fe80::1"),
            InetAddress.getByName("fd00::1")
        )
        for (bad in blockedIps) {
            val single = SafeUrlPolicy.check("https://rebind.example.com/") { listOf(bad) }
            assertEquals("local_address_not_allowed", (single as SafeUrlPolicy.Result.Denied).reason)

            val mixed = SafeUrlPolicy.check("https://rebind.example.com/") { listOf(publicIp, bad) }
            assertEquals("local_address_not_allowed", (mixed as SafeUrlPolicy.Result.Denied).reason)
        }

        val empty = SafeUrlPolicy.check("https://missing.example.com/") { emptyList() }
        assertEquals("dns_resolution_failed", (empty as SafeUrlPolicy.Result.Denied).reason)

        val throws = SafeUrlPolicy.check("https://error.example.com/") { throw UnknownHostException("fail") }
        assertEquals("dns_resolution_failed", (throws as SafeUrlPolicy.Result.Denied).reason)
    }

    @Test fun dnsTimeoutBoundReturnsDnsResolutionFailed() {
        assertEquals(2_000L, SafeUrlPolicy.DNS_TIMEOUT_MS)
        val result = SafeUrlPolicy.check("https://slow.example.com/") { host ->
            SafeUrlPolicy.resolveWithTimeout(host, timeoutMs = 50L) {
                Thread.sleep(500L)
                listOf(publicIp)
            }
        }
        assertEquals("dns_resolution_failed", (result as SafeUrlPolicy.Result.Denied).reason)
    }

    @Test fun blockedAddressClassifierCoversEveryNonPublicRange() {
        val ranges = mapOf(
            "ipv4-loopback" to listOf("127.0.0.1", "127.255.255.254"),
            "ipv6-loopback" to listOf("::1"),
            "ipv4-private" to listOf("10.0.0.1", "172.16.0.1", "192.168.1.1"),
            "ipv6-private-ula" to listOf("fc00::1", "fd12:3456:789a::1", "fec0::1"),
            "ipv4-link-local" to listOf("169.254.169.254"),
            "ipv6-link-local" to listOf("fe80::1"),
            "cgnat" to listOf("100.64.0.1", "100.127.255.254"),
            "ipv4-multicast" to listOf("224.0.0.1", "239.255.255.250"),
            "ipv6-multicast" to listOf("ff02::1"),
            "ipv4-unspecified" to listOf("0.0.0.0", "0.1.2.3"),
            "ipv6-unspecified" to listOf("::")
        )
        for ((rangeName, ips) in ranges) {
            for (ip in ips) {
                val addr = InetAddress.getByName(ip)
                val res = SafeUrlPolicy.check("https://range-test.example.com/") { listOf(addr) }
                assertTrue("$rangeName ($ip) should be denied", res is SafeUrlPolicy.Result.Denied)
                assertEquals("$rangeName ($ip)", "local_address_not_allowed", (res as SafeUrlPolicy.Result.Denied).reason)
            }
        }
    }
}