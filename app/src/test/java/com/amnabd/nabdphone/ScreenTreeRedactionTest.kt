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
    @Test fun redactsContentDescriptionForPasswordNodes() {
        val node = ScreenNode("EditText", "secret", "password field", "0,0,10,10", false, true, false, true)
        val json = ScreenTreeSerializer.toJson(node)
        assertTrue(json.contains("\"contentDescription\":null"))
        assertFalse(json.contains("password field"))
    }
    @Test fun keepsContentDescriptionForNonPasswordNodes() {
        val node = ScreenNode("ImageButton", null, "icon desc", "0,0,10,10", true, false, false, false)
        val json = ScreenTreeSerializer.toJson(node)
        assertTrue(json.contains("\"contentDescription\":\"icon desc\""))
    }
    @Test fun escapesControlChars() {
        val node = ScreenNode("TextView", "a\nb\rc\t", "desc\b\f", "0,0,10,10", false, false, false, false)
        val json = ScreenTreeSerializer.toJson(node)
        assertTrue(json.contains("\\n"))
        assertTrue(json.contains("\\r"))
        assertTrue(json.contains("\\t"))
        assertTrue(json.contains("\\b"))
        assertTrue(json.contains("\\f"))
    }
    @Test fun escapesBackslashAndQuote() {
        val node = ScreenNode("TextView", "a\\b\"c", null, "0,0,10,10", false, false, false, false)
        val json = ScreenTreeSerializer.toJson(node)
        assertTrue(json.contains("\\\\"))
        assertTrue(json.contains("\\\""))
    }
}