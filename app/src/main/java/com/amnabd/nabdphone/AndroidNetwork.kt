package com.amnabd.nabdphone

import android.content.Context
import android.net.ConnectivityManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Interfaces/addresses of the active Android network, passed to the Go helper so Tailscale's
 * netmon never needs the netlink route socket that Android denies to app UIDs.
 */
object AndroidNetwork {
    data class Address(val host: String, val prefix: Int)

    fun forEnvironment(ctx: Context): String = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val network = cm?.activeNetwork
        val lp = if (network != null) cm.getLinkProperties(network) else null
        format(
            lp?.interfaceName,
            lp?.linkAddresses?.mapNotNull { la ->
                val ip = la.address ?: return@mapNotNull null
                val host = ip.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                if (ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isAnyLocalAddress) null
                else Address(host, la.prefixLength)
            }
        )
    } catch (_: SecurityException) {
        ""
    } catch (_: RuntimeException) {
        ""
    }

    /** Pure encoder for env value NABD_ANDROID_NETWORK. */
    fun format(iface: String?, addresses: List<Address>?): String {
        val name = iface?.trim().orEmpty()
        if (name.isEmpty() || addresses.isNullOrEmpty()) return ""
        val cidrs = addresses
            .filter { it.prefix in 1..128 && it.host.isNotBlank() && it.host.none { c -> c.isWhitespace() } }
            .map { "${it.host}/${it.prefix}" }
            .distinct()
        if (cidrs.isEmpty()) return ""
        val addrs = JSONArray().apply { cidrs.forEach { put(it) } }
        val ifaceJson = JSONObject().put("name", name).put("addresses", addrs)
        return JSONObject()
            .put("default", name)
            .put("interfaces", JSONArray().put(ifaceJson))
            .toString()
    }
}
