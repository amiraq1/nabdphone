package com.amnabd.nabdphone

import java.security.MessageDigest
import java.util.Base64

/** PKCE S256 verification (RFC 7636). Fail closed on any malformed input. */
object Pkce {
    fun verify(codeVerifier: String, codeChallenge: String): Boolean {
        if (codeVerifier.isBlank() || codeChallenge.isBlank()) return false
        // RFC 7636 verifier charset/length
        if (codeVerifier.length !in 43..128) return false
        if (!codeVerifier.all { it.isLetterOrDigit() || it in "-._~" }) return false
        val digest = MessageDigest.getInstance("SHA-256").digest(codeVerifier.toByteArray(Charsets.US_ASCII))
        val computed = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        return computed == codeChallenge
    }
}