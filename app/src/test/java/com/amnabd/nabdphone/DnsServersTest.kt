package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Test

class DnsServersTest {
    @Test fun keepsIpLiteralsDropsZonesAndDuplicatesAndCapsTheList() {
        assertEquals("192.168.1.1,fe80::1,8.8.8.8", DnsServers.format(listOf("192.168.1.1", "fe80::1%wlan0", "8.8.8.8", "192.168.1.1")))
        assertEquals("1.1.1.1,1.0.0.1,8.8.8.8,8.8.4.4", DnsServers.format(listOf("1.1.1.1", "1.0.0.1", "8.8.8.8", "8.8.4.4", "9.9.9.9")))
    }

    @Test fun rejectsNamesAndEmptyInput() {
        assertEquals("", DnsServers.format(null))
        assertEquals("", DnsServers.format(listOf("", "dns.example.com", "x;rm")))
    }
}
