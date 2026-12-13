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
        "com.amnabd.nabdphone"
    )

    fun isSensitive(pkg: String?, guardPackages: List<String> = emptyList()): Boolean {
        if (pkg.isNullOrBlank()) return false
        val all = defaultPackages + guardPackages
        return all.any { p ->
            pkg == p || pkg.startsWith("$p.")
        }
    }
}