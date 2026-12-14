package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

/** F-03: the app's own screen (it shows the pairing code) is never readable. */
class SelfAppPolicyTest {
    private val self = "com.amnabd.nabdphone"

    @Test fun selfPackageIsInTheDefaultSensitiveList() {
        assertTrue(self in SensitiveApps.defaultPackages)
        assertTrue(SensitiveApps.isSensitive(self))
    }

    @Test fun selfIsRefusedEvenWhenTheGuardIsOff() {
        assertEquals("self_app", ReadPolicy.refusal(false, false, self, emptyList()))
        assertEquals("self_app", ReadPolicy.refusal(false, false, "$self.debug", emptyList()))
    }

    @Test fun selfIsRefusedWhenTheGuardIsOn() {
        // Self check runs before the guard, so the reason is the unconditional one.
        assertEquals("self_app", ReadPolicy.refusal(false, true, self, emptyList()))
    }

    @Test fun pauseAndUnknownStillTakePrecedence() {
        assertEquals("paused", ReadPolicy.refusal(true, false, self, emptyList()))
        assertEquals("unknown_foreground", ReadPolicy.refusal(false, false, null, emptyList()))
    }

    @Test fun lookalikePackagesAreNotSelf() {
        assertNull(ReadPolicy.refusal(false, false, "com.amnabd.nabdphonex", emptyList()))
        assertNull(ReadPolicy.refusal(false, false, "com.amnabd.other", emptyList()))
        assertFalse(ReadPolicy.isSelf(null))
    }

    @Test fun toolDispatcherMirrorsThePolicy() {
        assertEquals("self_app", ToolsDispatcher.checkAllowed("phone_get_tree", false, false, self, emptyList()))
        assertEquals("self_app", ToolsDispatcher.checkAllowed("phone_screenshot", false, false, self, emptyList()))
    }
}
