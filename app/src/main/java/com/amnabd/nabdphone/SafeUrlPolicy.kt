package com.amnabd.nabdphone

import java.net.InetAddress
import java.net.URI
import java.util.Locale

/**
 * Decides whether phone_open_url may open a URL. https only by default. Rejects every other scheme,
 * credentials in the URL, and hosts that point back at the phone or its local network (loopback,
 * private and link-local addresses, "localhost"), so the bridge cannot be used to call itself.
 * Pure: no DNS lookups are made (only IP literals are parsed).
 */
object SafeUrlPolicy {
    sealed interface Result {
        data class Allowed(val url: String) : Result
        data class Denied(val reason: String) : Result
    }

    const val MAX_LENGTH = 2048

    fun check(raw: String?, allowHttp: Boolean = false): Result {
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
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isMulticastAddress) return true
        val b = addr.address
        // Unique local IPv6 fc00::/7 and carrier-grade NAT 100.64.0.0/10.
        if (b.size == 16 && (b[0].toInt() and 0xfe) == 0xfc) return true
        if (b.size == 4 && b[0].toInt() == 100 && (b[1].toInt() and 0xc0) == 64) return true
        return false
    }
}