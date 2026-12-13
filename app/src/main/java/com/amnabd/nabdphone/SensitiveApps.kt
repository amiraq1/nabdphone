package com.amnabd.nabdphone

object SensitiveApps {
    val defaultPackages = listOf(
        "com.agilebits.onepassword",
        "com.lastpass.lpandroid",
        "com.bitwarden.mobile",
        "com.keepersecurity.android",
        "com.dashlane",
        "com.google.android.apps.authenticator2",
        "org.fedoraproject.keycloak",
        "com.authy.authy",
        "com.microsoft.azureauthenticator",
        "com.paypal.android.p2pmobile",
        "com.venmo",
        "com.cashapp",
        "com.zellepay.zelle",
        "com.chase.sig.android",
        "com.bankofamerica",
        "com.wellsfargo.mobile"
    )

    fun isSensitive(pkg: String?, guardPackages: List<String> = emptyList()): Boolean {
        if (pkg.isNullOrBlank()) return false
        val all = defaultPackages + guardPackages
        return all.any { p ->
            pkg == p || pkg.startsWith("$p.")
        }
    }
}