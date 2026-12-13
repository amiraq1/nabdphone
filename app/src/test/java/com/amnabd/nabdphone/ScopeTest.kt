package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class ScopeTest {
    @Test fun readAllowed() { assertNull(Scope.validate(listOf("phone:read"))) }
    @Test fun controlRefused() { assertEquals("invalid_scope", Scope.validate(listOf("phone:control"))) }
    @Test fun mixedRefused() { assertEquals("invalid_scope", Scope.validate(listOf("phone:read","phone:control"))) }
    @Test fun emptyRefused() { assertEquals("invalid_scope", Scope.validate(emptyList())) }
    @Test fun containsControl() { assertTrue(Scope.containsControl(listOf("phone:control"))) }
}