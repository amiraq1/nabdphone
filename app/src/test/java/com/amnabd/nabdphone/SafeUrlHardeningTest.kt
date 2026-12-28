package com.amnabd.nabdphone

import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class SafeUrlHardeningTest {

    private fun check(address: String) =
        SafeUrlPolicy.check("https://example.com", resolve = { listOf(InetAddress.getByName(address)) })

    @Test fun privateIpv4InsideIpv6IsDenied() {
        // NAT64 of 127.0.0.1, then 6to4 of 192.168.0.1
        listOf("64:ff9b::7f00:1", "2002:c0a8:1::1", "255.255.255.255").forEach {
            assertTrue(it, check(it) is SafeUrlPolicy.Result.Denied)
        }
    }

    @Test fun ianaNonGlobalRangesAreDenied() {
        listOf(
            "192.0.2.1", "198.18.0.1", "198.19.255.1", "198.51.100.1", "203.0.113.1",
            "2001:db8::1", "64:ff9b:1::7f00:1"
        ).forEach {
            assertTrue(it, check(it) is SafeUrlPolicy.Result.Denied)
        }
    }

    @Test fun publicIpv4InsideNat64IsAllowed() {
        assertTrue(check("64:ff9b::808:808") is SafeUrlPolicy.Result.Allowed)
    }
}
