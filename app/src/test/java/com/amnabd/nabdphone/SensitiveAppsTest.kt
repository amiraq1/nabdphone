package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class SensitiveAppsTest {
    @Test fun exactMatch() { assertTrue(SensitiveApps.isSensitive("com.bitwarden.mobile")) }
    @Test fun prefixMatch() { assertTrue(SensitiveApps.isSensitive("com.bitwarden.mobile.debug")) }
    @Test fun nonSensitive() { assertFalse(SensitiveApps.isSensitive("com.example.app")) }
    @Test fun userAddition() { assertTrue(SensitiveApps.isSensitive("com.foo", listOf("com.foo"))) }
    @Test fun nullPackage() { assertFalse(SensitiveApps.isSensitive(null)) }
}