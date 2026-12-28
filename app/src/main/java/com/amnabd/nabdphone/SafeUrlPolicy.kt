package com.amnabd.nabdphone

import java.net.InetAddress
import java.net.URI
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Decides whether phone_open_url may open a URL. https only by default. Rejects every other scheme,
 * credentials in the URL, hosts that point back at the phone or its local network (loopback,
 * private and link-local addresses, "localhost"), and hosts whose DNS resolution returns any
 * non-public address or fails.
 *
 * Defense-in-depth only: the browser re-resolves the hostname when ACTION_VIEW opens the URL, so
 * DNS-rebinding TOCTOU remains. There is no per-action human approval to catch it.
 */
object SafeUrlPolicy {
    sealed interface Result {
        data class Allowed(val url: String) : Result
        data class Denied(val reason: String) : Result
    }

    const val MAX_LENGTH = 2048
    const val DNS_TIMEOUT_MS = 2_000L

    /**
     * Single bounded DNS lookup with no retry loop; fails closed (empty list) on error or timeout.
     *
     * `getaddrinfo` cannot be interrupted, so lookups run on a small dedicated pool: hung
     * resolvers can exhaust only that pool (further lookups fail closed), never the common pool.
     */
    fun defaultResolve(host: String): List<InetAddress> = resolveWithTimeout(host)

    private val dnsExecutor = ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS, SynchronousQueue<Runnable>(), { task ->
        Thread(task, "nabd-dns").apply { isDaemon = true }
    })

    internal fun resolveWithTimeout(
        host: String,
        timeoutMs: Long = DNS_TIMEOUT_MS,
        lookup: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }
    ): List<InetAddress> {
        return try {
            CompletableFuture.supplyAsync({ lookup(host) }, dnsExecutor).get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun check(
        raw: String?,
        allowHttp: Boolean = false,
        resolve: (String) -> List<InetAddress> = ::defaultResolve
    ): Result {
        if (raw.isNullOrBlank()) return Result.Denied("invalid_url")
        val s = raw.trim()
        if (s.length > MAX_LENGTH || s.any { it.isISOControl() || it.isWhitespace() }) return Result.Denied("invalid_url")
        val uri = try { URI(s) } catch (_: Exception) { return Result.Denied("invalid_url") }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return Result.Denied("invalid_url")
        val schemeOk = scheme == "https" || (allowHttp && scheme == "http")
        if (!schemeOk) return Result.Denied("scheme_not_allowed")
        if (uri.rawUserInfo != null) return Result.Denied("credentials_in_url")
        if (uri.rawAuthority?.contains('@') == true) return Result.Denied("credentials_in_url")
        val host = (uri.host ?: unicodeHost(uri))?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return Result.Denied("invalid_url")
        if (host.isEmpty()) return Result.Denied("invalid_url")
        if (isLocalHost(host)) return Result.Denied("local_address_not_allowed")
        val addrs = try { resolve(host) } catch (_: Exception) { return Result.Denied("dns_resolution_failed") }
        if (addrs.isEmpty()) return Result.Denied("dns_resolution_failed")
        if (addrs.any { isBlockedAddress(it) }) return Result.Denied("local_address_not_allowed")
        return Result.Allowed(s)
    }

    /** java.net.URI leaves host null for non-ASCII names; convert such a name to punycode ourselves. */
    private fun unicodeHost(uri: URI): String? {
        val auth = uri.authority ?: return null
        val port = auth.substringAfterLast(':', "")
        val h = if (':' in auth && port.all { it.isDigit() }) auth.substringBeforeLast(':') else auth
        if (h.startsWith("[")) return null
        return try { java.net.IDN.toASCII(h).takeIf { it.isNotEmpty() } } catch (_: Exception) { null }
    }
    private fun isLocalHost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) return true
        val h = host.removePrefix("[").removeSuffix("]")
        if (h.contains(':')) return isBlockedLiteral(h)
        // A host whose last label is a number (decimal or 0x hex) is an IP in some notation (2130706433, 0x7f.1, 017.0.0.1).
        if (h.matches(Regex("[0-9a-fx.]+")) && h.substringAfterLast('.').matches(Regex("0x[0-9a-f]*|[0-9]+"))) {
            val octets = h.split('.')
            val canonical = octets.size == 4 && octets.all { it.matches(Regex("(0|[1-9][0-9]{0,2})")) && it.toInt() <= 255 }
            if (!canonical) return true
            return isBlockedLiteral(h)
        }
        return false
    }

    private fun isBlockedLiteral(h: String): Boolean {
        val addr = try { InetAddress.getByName(h) } catch (_: Exception) { return true }
        return isBlockedAddress(addr)
    }

    /** IPv4 carried inside NAT64 (64:ff9b::/96) or 6to4 (2002::/16), else null. */
    private fun embeddedIpv4(b: ByteArray): InetAddress? {
        if (b.size != 16) return null
        val nat64Prefix = byteArrayOf(0, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)
        return when {
            b.copyOfRange(0, 12).contentEquals(nat64Prefix) -> InetAddress.getByAddress(b.copyOfRange(12, 16))
            b[0].toInt() == 0x20 && b[1].toInt() == 0x02 -> InetAddress.getByAddress(b.copyOfRange(2, 6))
            else -> null
        }
    }

    private fun isBlockedAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isMulticastAddress) return true
        val b = addr.address
        embeddedIpv4(b)?.let { return isBlockedAddress(it) }
        // Reserved 240.0.0.0/4, including broadcast.
        if (b.size == 4 && (b[0].toInt() and 0xf0) == 0xf0) return true
        // Unique local IPv6 fc00::/7, IPv4 "this network" 0.0.0.0/8, and carrier-grade NAT 100.64.0.0/10.
        if (b.size == 16 && (b[0].toInt() and 0xfe) == 0xfc) return true
        if (b.size == 4 && b[0].toInt() == 0) return true
        if (b.size == 4 && (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64) return true
        // IANA special-purpose ranges that are not globally reachable:
        // TEST-NET-1/2/3, benchmarking 198.18.0.0/15, documentation 2001:db8::/32,
        // and local-use NAT64 64:ff9b:1::/48.
        if (b.size == 4) {
            val o = IntArray(4) { b[it].toInt() and 0xff }
            if (o[0] == 192 && o[1] == 0 && o[2] == 2) return true
            if (o[0] == 198 && o[1] in 18..19) return true
            if (o[0] == 198 && o[1] == 51 && o[2] == 100) return true
            if (o[0] == 203 && o[1] == 0 && o[2] == 113) return true
        }
        if (b.size == 16) {
            val o = IntArray(16) { b[it].toInt() and 0xff }
            if (o[0] == 0x20 && o[1] == 0x01 && o[2] == 0x0d && o[3] == 0xb8) return true
            if (o[0] == 0 && o[1] == 0x64 && o[2] == 0xff && o[3] == 0x9b && o[4] == 0 && o[5] == 1) return true
        }
        return false
    }
}