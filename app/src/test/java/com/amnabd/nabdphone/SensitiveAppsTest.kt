package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class SensitiveAppsTest {
    @Test fun exactMatch() { assertTrue(SensitiveApps.isSensitive("com.x8bit.bitwarden")) }
    @Test fun prefixMatch() { assertTrue(SensitiveApps.isSensitive("com.x8bit.bitwarden.debug")) }
    @Test fun chasePrefix() { assertTrue(SensitiveApps.isSensitive("com.chase.sig.android")) }
    @Test fun nonSensitive() { assertFalse(SensitiveApps.isSensitive("com.example.app")) }
    @Test fun userAddition() { assertTrue(SensitiveApps.isSensitive("com.foo", listOf("com.foo"))) }
    @Test fun nullPackage() { assertFalse(SensitiveApps.isSensitive(null)) }
    @Test fun newPackages() {
        assertTrue(SensitiveApps.isSensitive("proton.android.pass"))
        assertTrue(SensitiveApps.isSensitive("org.fedorahosted.freeotp"))
        assertTrue(SensitiveApps.isSensitive("com.beemdevelopment.aegis"))
        assertTrue(SensitiveApps.isSensitive("com.google.android.apps.walletnfcrel"))
        assertTrue(SensitiveApps.isSensitive("com.azure.authenticator"))
        assertTrue(SensitiveApps.isSensitive("com.squareup.cash"))
        assertTrue(SensitiveApps.isSensitive("com.infonow.bofa"))
        assertTrue(SensitiveApps.isSensitive("com.wf.wellsfargomobile"))
    }

    @Test fun verifiedBankingAndWalletPackages() {
        for (pkg in listOf(
            "mobi.foo.zaincash",
            "iq.qicard.qipay.prod",
            "com.icsfs.rtb",
            "iq.tabadul.x",
            "com.nymcard.neo",
            "com.revolut.revolut",
            "com.binance.dev",
            "com.ap.asiapay",
            "com.nasswallet.customer",
            "eg.gov.cbe.instapay",
            "com.alrajhibank.mobile",
            "com.snb.mobile",
            "com.qnb.mobile.android"
        )) {
            assertTrue("Expected $pkg to be sensitive", SensitiveApps.isSensitive(pkg))
        }
    }
}