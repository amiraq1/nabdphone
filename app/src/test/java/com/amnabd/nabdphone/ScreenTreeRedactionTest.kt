package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class ScreenTreeRedactionTest {
    @Test fun redactsPasswordText() {
        val node = ScreenNode("EditText", "secret123", null, "0,0,10,10", false, true, false, true)
        val json = ScreenTreeSerializer.toJson(node)
        assertTrue(json.contains("\"text\":null"))
        assertFalse(json.contains("secret123"))
    }
    @Test fun keepsNormalText() {
        val node = ScreenNode("TextView", "hello", null, "0,0,10,10", false, false, false, false)
        val json = ScreenTreeSerializer.toJson(node)
        assertTrue(json.contains("\"text\":\"hello\""))
    }
}