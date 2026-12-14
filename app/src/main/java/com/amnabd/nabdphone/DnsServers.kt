package com.amnabd.nabdphone

import android.content.Context
import android.net.ConnectivityManager

/** DNS servers of the active network. Android has no /etc/resolv.conf, so the Go helper needs them passed in. */
object DnsServers {
    /** Comma separated IP literals, or an empty string when unknown (the helper then falls back). */
    fun forEnvironment(ctx: Context): String = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val network = cm?.activeNetwork
        val props = if (network != null) cm.getLinkProperties(network) else null
        format(props?.dnsServers?.mapNotNull { it.hostAddress })
    } catch (_: SecurityException) {
        ""
    } catch (_: RuntimeException) {
        ""
    }

    /** Pure part: keeps plain IP literals (drops IPv6 zone suffixes), at most [MAX], de-duplicated. */
    fun format(addresses: List<String>?): String =
        addresses.orEmpty()
            .map { it.substringBefore('%') }
            .filter { it.isNotBlank() && it.all { c -> c.isDigit() || c == '.' || c == ':' || c in 'a'..'f' || c in 'A'..'F' } }
            .distinct()
            .take(MAX)
            .joinToString(",")

    const val MAX = 4
}
