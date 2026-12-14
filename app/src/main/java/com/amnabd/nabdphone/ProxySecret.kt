package com.amnabd.nabdphone

import java.security.SecureRandom
import java.util.Base64

/**
 * Per-run secret shared only between this process and the tunnel helper (passed through the
 * helper's environment). Memory only: never written to disk, preferences or logs. A new value is
 * generated each time the tunnel starts, so a leaked old value is useless.
 */
object ProxySecret {
    @Volatile
    private var current: String? = null

    fun value(): String? = current

    @Synchronized
    fun generate(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        current = secret
        return secret
    }

    @Synchronized
    fun clear() {
        current = null
    }
}
