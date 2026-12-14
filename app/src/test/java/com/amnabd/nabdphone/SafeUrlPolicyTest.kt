package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class SafeUrlPolicyTest {
    private fun allowed(u: String) = SafeUrlPolicy.check(u) is SafeUrlPolicy.Result.Allowed
    private fun reason(u: String?) = (SafeUrlPolicy.check(u) as SafeUrlPolicy.Result.Denied).reason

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
        assertTrue(SafeUrlPolicy.check("http://example.com", allowHttp = true) is SafeUrlPolicy.Result.Allowed)
        assertTrue(SafeUrlPolicy.check("http://127.0.0.1/", allowHttp = true) is SafeUrlPolicy.Result.Denied)
    }

    @Test fun rejectsCredentialsAndMalformedInput() {
        assertEquals("credentials_in_url", reason("https://user:pw@example.com/"))
        assertEquals("credentials_in_url", reason("https://example.com@127.0.0.1/"))
        for (u in listOf(null, "", "   ", "not a url", "https://", "https:///x", "https://exa mple.com", "https://example.com/\u0000", "https://a.com/" + "x".repeat(3000)))
            assertFalse(u.toString(), allowed(u.orEmpty()))
    }
}