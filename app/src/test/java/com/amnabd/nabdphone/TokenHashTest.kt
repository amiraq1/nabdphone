package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class TokenHashTest {
    @Test fun deterministic() {
        assertEquals(TokenHash.sha256Hex("abc"), TokenHash.sha256Hex("abc"))
    }
    @Test fun differentInputsDiffer() {
        assertNotEquals(TokenHash.sha256Hex("abc"), TokenHash.sha256Hex("abd"))
    }
    @Test fun equalsHash() {
        val h = TokenHash.sha256Hex("tok")
        assertTrue(TokenHash.equalsHash("tok", h))
        assertFalse(TokenHash.equalsHash("other", h))
    }
}