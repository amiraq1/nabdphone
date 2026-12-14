package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

/** F-15: an explicit redirect_uri port must be 1..65535. */
class RedirectUriPortTest {
    private fun ok(uri: String) = OAuthStore.isValidRedirectUri(uri)

    @Test fun outOfRangePortsAreRejected() {
        assertFalse(ok("http://127.0.0.1:99999/cb"))
        assertFalse(ok("http://127.0.0.1:0/cb"))
        assertFalse(ok("http://127.0.0.1:65536/cb"))
        assertFalse(ok("http://127.0.0.1:99999999999999999999/cb"))
        assertFalse(ok("http://[::1]:70000/cb"))
        assertFalse(ok("https://app.example:99999/cb"))
    }

    @Test fun malformedPortsAreRejected() {
        assertFalse(ok("http://127.0.0.1:/cb"))
        assertFalse(ok("http://127.0.0.1:80a/cb"))
        assertFalse(ok("http://127.0.0.1:-1/cb"))
    }

    @Test fun validPortsAreAccepted() {
        assertTrue(ok("http://127.0.0.1:8080/cb"))
        assertTrue(ok("http://127.0.0.1:1/cb"))
        assertTrue(ok("http://127.0.0.1:65535/cb"))
        assertTrue(ok("http://[::1]:8080/cb"))
        assertTrue(ok("http://localhost:9999/callback"))
        assertTrue(ok("http://127.0.0.1/cb"))
        assertTrue(ok("https://app.example/cb"))
        assertTrue(ok("https://app.example:8443/cb"))
    }

    @Test fun earlierRejectionsStillHold() {
        assertFalse(ok("http://127.0.0.1@evil.example/cb"))
        assertFalse(ok("http://127.0.0.1:8080/cb#frag"))
        assertFalse(ok("javascript:alert(1)"))
        assertFalse(ok("http://evil.example/cb"))
    }
}
