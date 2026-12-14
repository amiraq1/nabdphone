package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class ScopeTest {
    @Test fun readAllowed() { assertNull(Scope.validate(listOf("phone:read"))) }
    @Test fun controlAllowed() { assertNull(Scope.validate(listOf("phone:control"))) }
    @Test fun unknownRefused() { assertEquals("invalid_scope", Scope.validate(listOf("phone:root"))) }
    @Test fun withReadAddsRead() { assertEquals(listOf("phone:control", "phone:read"), Scope.withRead(listOf("phone:control"))) }
    @Test fun mixedAllowed() { assertNull(Scope.validate(listOf("phone:read","phone:control"))) }
    @Test fun emptyRefused() { assertEquals("invalid_scope", Scope.validate(emptyList())) }
    @Test fun containsControl() { assertTrue(Scope.containsControl(listOf("phone:control"))) }
    @Test fun parseSplitsAndTrims() {
        assertEquals(listOf("phone:read"), Scope.parse("  phone:read "))
        assertEquals(listOf("phone:read", "phone:control"), Scope.parse("phone:read\t phone:control"))
        assertEquals(emptyList<String>(), Scope.parse(null))
        assertEquals(emptyList<String>(), Scope.parse("   "))
    }
}