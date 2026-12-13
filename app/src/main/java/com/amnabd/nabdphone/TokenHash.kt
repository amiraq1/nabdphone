package com.amnabd.nabdphone

import java.security.MessageDigest

/** Tokens are stored only as SHA-256 hashes. */
object TokenHash {
    fun sha256Hex(token: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }
    fun equalsHash(token: String, storedHash: String): Boolean {
        val computed = sha256Hex(token)
        val expected = storedHash.trim().lowercase()
        if (computed.length != expected.length) return false
        return MessageDigest.isEqual(
            computed.toByteArray(Charsets.US_ASCII),
            expected.toByteArray(Charsets.US_ASCII)
        )
    }
}