package com.amnabd.nabdphone

import org.json.JSONObject

/** What the Tailscale helper process is doing, as reported by its JSON-lines events. */
sealed interface TunnelState {
    object Stopped : TunnelState
    object Starting : TunnelState
    data class AuthRequired(val url: String) : TunnelState
    data class Ready(val fqdn: String, val mode: NetMode) : TunnelState

    /**
     * [fatal] errors (bad configuration, rejected login) are not retried automatically.
     * [detail] is a redacted, bounded diagnostic from the helper for the UI and log.
     */
    data class Failed(val code: String, val fatal: Boolean, val detail: String = "") : TunnelState
}

/**
 * Pure parser and state machine for the helper's stdout (one JSON object per line):
 * `starting`, `auth_required` (authUrl), `ready` (fqdn, mode), `stopped`, `error` (code).
 * Everything coming from the process is validated again here, because the Kotlin side trusts
 * the reported name for building the public issuer URL. Malformed or unknown lines are
 * ignored and never throw, so garbage on stdout cannot break the supervisor.
 */
class TunnelStateMachine(private val expectedMode: NetMode) {

    @Volatile
    var state: TunnelState = TunnelState.Stopped
        private set

    /** Number of lines that were not understood (diagnostics only). */
    @Volatile
    var ignoredLines: Int = 0
        private set

    fun reset(to: TunnelState = TunnelState.Stopped) {
        state = to
    }

    /** Feeds one stdout line; returns the new state if it changed, else null. */
    fun onLine(line: String): TunnelState? {
        // A fatal failure is final for this run: later lines (such as a trailing "stopped") cannot clear it.
        (state as? TunnelState.Failed)?.let { if (it.fatal) return null }
        val next = parse(line)
        if (next == null) {
            ignoredLines++
            return null
        }
        if (next == state) return null
        state = next
        return next
    }

    /** The process ended without saying `stopped`; keep the last failure (with its detail) if there was one. */
    fun onProcessExit(): TunnelState {
        val current = state
        val next = if (current is TunnelState.Failed) current else TunnelState.Failed("exited", false)
        state = next
        return next
    }

    private fun parse(line: String): TunnelState? {
        if (line.length > MAX_LINE) return null
        val obj = try {
            JSONObject(line.trim())
        } catch (e: Exception) {
            return null
        }
        return when (obj.optString("event")) {
            "starting" -> TunnelState.Starting
            "stopped" -> TunnelState.Stopped
            "auth_required" -> {
                val url = obj.optString("authUrl")
                if (isTrustedAuthUrl(url)) TunnelState.AuthRequired(url) else null
            }
            "ready" -> {
                val fqdn = obj.optString("fqdn").trim().trimEnd('.').lowercase()
                val mode = NetMode.entries.firstOrNull { it.key == obj.optString("mode") && it.external }
                when {
                    !isValidFqdn(fqdn) || mode == null -> null
                    mode != expectedMode -> TunnelState.Failed("mode_mismatch", true)
                    else -> TunnelState.Ready(fqdn, mode)
                }
            }
            "error" -> {
                val code = obj.optString("code")
                val detail = sanitizeDetail(obj.optString("detail"))
                when {
                    code in FATAL_CODES -> TunnelState.Failed(code, true, detail)
                    code in RETRYABLE_CODES -> TunnelState.Failed(code, false, detail)
                    else -> TunnelState.Failed("internal", false, detail)
                }
            }
            else -> null
        }
    }

    companion object {
        private const val MAX_LINE = 4096
        private const val MAX_DETAIL = 300
        val FATAL_CODES = setOf(
            "bad_config", "auth_failed", "binary_missing", "mode_mismatch",
            "state_dir_unwritable", "authkey_unreadable"
        )
        val RETRYABLE_CODES = setOf(
            "network", "network_setup", "listen_failed", "funnel_disabled", "https_disabled",
            "internal", "exited"
        )

        private val tsKeyPattern = Regex("(?i)tskey-[a-z0-9_-]+")
        private val bearerPattern = Regex("(?i)\\b(bearer|authorization:)\\s+[^\\s,;]+")
        private val secretPattern = Regex("(?i)\\b(auth[_ -]?key|authkey|token|secret|password|passwd|client_secret)=[^\\s&,;]+")
        private val whitespacePattern = Regex("\\s+")

        /** Defense in depth on top of the helper's redaction: one short line, no key material. */
        fun sanitizeDetail(raw: String): String {
            if (raw.isEmpty()) return ""
            var s = tsKeyPattern.replace(raw, "[redacted]")
            s = bearerPattern.replace(s) { m -> m.groupValues[1] + " [redacted]" }
            s = secretPattern.replace(s) { m -> m.groupValues[1] + "=[redacted]" }
            s = s.map { c -> if (c.code < 0x20 || c.code == 0x7f) ' ' else c }.joinToString("")
            s = whitespacePattern.replace(s.trim(), " ")
            if (s.length > MAX_DETAIL) s = s.take(MAX_DETAIL - 3) + "..."
            return s
        }

        private val fqdnPattern = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*\\.ts\\.net")

        /** Only a MagicDNS name under `.ts.net` can become the public issuer. */
        fun isValidFqdn(name: String): Boolean = name.length <= 253 && fqdnPattern.matches(name)

        /** The login link is opened in a browser, so it must be https on a tailscale.com host. */
        fun isTrustedAuthUrl(url: String): Boolean {
            if (url.length > 2048 || url.any { it.isWhitespace() || it.code < 0x20 }) return false
            val u = try {
                java.net.URI(url)
            } catch (e: Exception) {
                return false
            }
            val host = u.host?.lowercase() ?: return false
            return u.scheme == "https" && u.userInfo == null && (host == "tailscale.com" || host.endsWith(".tailscale.com"))
        }
    }
}

/** Restart delays for transient helper failures: 2 s doubling up to 60 s. */
object RestartPolicy {
    const val BASE_MS = 2_000L
    const val MAX_MS = 60_000L

    /** A run that lasted this long counts as healthy and resets the attempt counter. */
    const val HEALTHY_AFTER_MS = 120_000L

    fun delayMs(attempt: Int): Long {
        if (attempt < 0) return BASE_MS
        if (attempt >= 5) return MAX_MS // 2000 * 2^5 = 64000 > MAX
        return minOf(BASE_MS shl attempt, MAX_MS)
    }
}
