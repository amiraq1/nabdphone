package com.amnabd.nabdphone

import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/**
 * A tunnel run that exits late must not wipe the secret a newer run generated: the newer
 * helper would keep presenting a secret the app no longer holds and every proxied request
 * would be refused as "untrusted proxy headers".
 */
class ProxySecretTest {

    @After fun reset() {
        ProxySecret.clear()
    }

    @Test fun clearingAnOldSecretDoesNotWipeTheNewerOne() {
        val old = ProxySecret.generate()
        val newer = ProxySecret.generate()
        assertNotEquals(old, newer)
        ProxySecret.clearIfMatches(old)
        assertEquals(newer, ProxySecret.value())
    }

    @Test fun clearingTheCurrentSecretRemovesIt() {
        val secret = ProxySecret.generate()
        ProxySecret.clearIfMatches(secret)
        assertNull(ProxySecret.value())
    }
}
