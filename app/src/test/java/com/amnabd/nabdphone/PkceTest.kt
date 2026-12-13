package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class PkceTest {
    @Test fun validS256() {
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertTrue(Pkce.verify(verifier, challenge))
    }
    @Test fun wrongVerifierFails() {
        assertFalse(Pkce.verify("wrong", "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"))
    }
    @Test fun blankFails() { assertFalse(Pkce.verify("", "x")); assertFalse(Pkce.verify("abc", "")) }
    @Test fun tooShortFails() { assertFalse(Pkce.verify("short", "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM")) }
}