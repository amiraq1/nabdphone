package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class ReadToolsTest {
    @Test fun pausedRefusesTree() {
        assertEquals("paused", ToolsDispatcher.checkAllowed("phone_get_tree", true, true, "com.example", emptyList()))
    }
    @Test fun unknownForegroundRefusesScreenshot() {
        assertEquals("unknown_foreground", ToolsDispatcher.checkAllowed("phone_screenshot", false, true, null, emptyList()))
    }
    @Test fun allowedWhenClean() {
        assertNull(ToolsDispatcher.checkAllowed("phone_get_tree", false, true, "com.example.app", emptyList()))
    }
    @Test fun statusAllowedWhilePaused() {
        assertNull(ToolsDispatcher.checkAllowed("phone_status", true, true, null, emptyList()))
    }
}