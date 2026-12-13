package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class ReadPolicyTest {
    @Test fun defaultsAreSafe() { assertTrue(ReadPolicy.DEFAULT_GUARD); assertFalse(ReadPolicy.DEFAULT_PAUSE) }
    @Test fun pausedOverridesEverything() { assertEquals("paused", ReadPolicy.refusal(true, false, "com.example.app", emptyList())) }
    @Test fun unknownAlwaysFailsClosed() {
        assertEquals("unknown_foreground", ReadPolicy.refusal(false, true, null, emptyList()))
        assertEquals("unknown_foreground", ReadPolicy.refusal(false, false, "  ", emptyList()))
    }
    @Test fun protectedAndUnprotected() {
        assertEquals("sensitive_app", ReadPolicy.refusal(false, true, "com.x8bit.bitwarden.debug", emptyList()))
        assertNull(ReadPolicy.refusal(false, false, "com.x8bit.bitwarden", emptyList()))
        assertNull(ReadPolicy.refusal(false, true, "com.example.app", emptyList()))
        assertEquals("sensitive_app", ReadPolicy.refusal(false, true, "com.foo.app.debug", listOf("com.foo.app")))
    }
}
