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
        val node = ScreenNode("TextView", "a\nb\rc\t", "desc\b\u000C", "0,0,10,10", false, false, false, false)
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
    @Test fun redactsNestedPasswordFields() {
        val child = ScreenNode("EditText", "nested-secret", "secret-desc", "0,0,1,1", false, true, false, true)
        val parent = ScreenNode("View", "public", null, "0,0,1,1", false, false, false, false, listOf(child))
        val json = ScreenTreeSerializer.toJson(parent)
        assertFalse(json.contains("nested-secret")); assertFalse(json.contains("secret-desc"))
        assertTrue(json.contains("public"))
        org.json.JSONObject(json) // Valid JSON, including nested children.
    }
}