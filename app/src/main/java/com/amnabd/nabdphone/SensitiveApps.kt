package com.amnabd.nabdphone

object SensitiveApps {
    val defaultPackages = listOf(
        "com.agilebits.onepassword",
        "com.lastpass.lpandroid",
        "com.x8bit.bitwarden",
        "com.keepersecurity.android",
        "com.dashlane",
        "com.google.android.apps.authenticator2",
        "org.fedorahosted.freeotp",
        "com.authy.authy",
        "com.azure.authenticator",
        "proton.android.pass",
        "com.beemdevelopment.aegis",
        "com.paypal.android.p2pmobile",
        "com.venmo",
        "com.squareup.cash",
        "com.zellepay.zelle",
        "com.chase",
        "com.infonow.bofa",
        "com.wf.wellsfargomobile",
        "com.google.android.apps.walletnfcrel",
        "com.amnabd.nabdphone",
        // Verified on connected device CEBIIVXCPB8T5HPZ (adb shell pm list packages -3):
        "mobi.foo.zaincash",                 // ZainCash (Iraq)
        "iq.qicard.qipay.prod",              // SuperQi / QiPay (Iraq; also Play Store)
        "com.icsfs.rtb",                     // RTB Mobile Banking (Iraq)
        "iq.tabadul.x",                      // Tabadul (Iraq)
        "com.nymcard.neo",                   // Neo / NymCard (Iraq)
        "com.sslwireless.fastpay",           // FastPay
        "com.revolut.revolut",               // Revolut
        "com.binance.dev",                   // Binance
        "com.okinc.okex.gp",                 // OKX
        "app.phantom",                       // Phantom Wallet
        "org.toshi",                         // Coinbase Wallet
        "app.hashpack.wallet.twa",           // HashPack Wallet
        "com.eg.android.AlipayGphone",       // Alipay
        "com.unionpay.intl",                 // UnionPay
        "com.satispay.customer",             // Satispay
        "id.dana",                           // DANA Wallet
        "com.shopeepay.id",                  // ShopeePay
        "com.gojek.gopay",                   // GoPay
        "com.gojek.gopaymerchant",           // GoPay Merchant
        "id.co.bankbkemobile.digitalbank",   // Bank Neo Commerce
        "io.musepay.app.prod",               // MusePay
        "com.dtc.wallet.app",                // DTC Wallet
        "com.google.android.apps.credentialmanager", // Google Credential Manager
        // Verified from Google Play Store listings:
        "com.ap.asiapay",                    // AsiaPay (Iraq)
        "com.nasswallet.customer",           // NassWallet (Iraq)
        "eg.gov.cbe.instapay",               // InstaPay Egypt
        "com.alrajhibank.mobile",            // Al Rajhi Bank
        "com.snb.mobile",                    // SNB Mobile
        "com.qnb.mobile.android"             // QNB Mobile
    )

    fun isSensitive(pkg: String?, guardPackages: List<String> = emptyList()): Boolean {
        if (pkg.isNullOrBlank()) return false
        val all = defaultPackages + guardPackages
        return all.any { p ->
            pkg == p || pkg.startsWith("$p.")
        }
    }
}