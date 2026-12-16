package com.amnabd.nabdphone

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Pure JVM-testable integrity, constant-time auth, and Phase 1 command-surface checks
 * for the background display helper.
 */
object BgDisplayIntegrity {
    private val HEX_SHA256 = Regex("^[0-9a-f]{64}$")
    private val INT_ARG = Regex("^[1-9][0-9]{0,4}$")

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b.toInt() and 0xff))
        }
        return sb.toString()
    }

    /**
     * Parses `sha256sum <path>` output from the device and compares against [expectedHex].
     * Fails closed on any mismatch or malformed output.
     */
    fun verifyDeviceSha256(expectedHex: String, sha256SumOutput: String?): Boolean {
        if (sha256SumOutput.isNullOrBlank()) return false
        val expected = expectedHex.trim().lowercase()
        if (!HEX_SHA256.matches(expected)) return false
        val actual = sha256SumOutput.trim().split(Regex("\\s+")).firstOrNull()?.lowercase() ?: return false
        if (!HEX_SHA256.matches(actual)) return false
        return constantTimeEquals(expected, actual)
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        val x = a.toByteArray(StandardCharsets.UTF_8)
        val y = b.toByteArray(StandardCharsets.UTF_8)
        var diff = x.size xor y.size
        val n = minOf(x.size, y.size)
        for (i in 0 until n) {
            diff = diff or (x[i].toInt() xor y[i].toInt())
        }
        return diff == 0
    }

    /**
     * Enforces the Phase 1 fixed minimal command surface:
     * PING, VERSION, CREATE <w> <h> <dpi>, RELEASE, STATUS.
     * Rejects LAUNCH, FRAME, INPUT, generic shell, or malformed arguments.
     */
    fun isAllowedHelperCommand(command: String): Boolean {
        val trimmed = command.trim()
        if (trimmed.isEmpty() || trimmed.contains('\n') || trimmed.contains('\r')) return false
        val parts = trimmed.split(Regex("\\s+"))
        return when (parts[0]) {
            "PING", "VERSION", "RELEASE", "STATUS" -> parts.size == 1
            "CREATE" -> {
                if (parts.size != 4 ||
                    !INT_ARG.matches(parts[1]) ||
                    !INT_ARG.matches(parts[2]) ||
                    !INT_ARG.matches(parts[3])
                ) {
                    return false
                }
                val w = parts[1].toIntOrNull() ?: return false
                val h = parts[2].toIntOrNull() ?: return false
                val dpi = parts[3].toIntOrNull() ?: return false
                w in 1..8192 && h in 1..8192 && dpi in 72..1200
            }
            else -> false
        }
    }
}
