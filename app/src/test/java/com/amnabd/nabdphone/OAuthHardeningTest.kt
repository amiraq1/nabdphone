package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

class OAuthHardeningTest {

    @Test fun refusedReplayOfRedeemedCodeRevokesItsTokens() {
        val store = OAuthStore()
        val redirect = "http://127.0.0.1:9999/cb"
        val verifier = "a".repeat(43)
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        val client = (store.registerClient("c", listOf(redirect), null, NOW) as RegisterOutcome.Success).client
        val code = (store.createAuthorizationCode(client.clientId, redirect, Scope.READ, challenge, NOW)
            as CreateCodeOutcome.Success).code
        val tokens = store.exchangeAuthorizationCode(code, client.clientId, redirect, verifier, null, NOW)
            as TokenOutcome.Success

        store.invalidateAuthorizationCode(code)

        assertEquals(AccessOutcome.Invalid("revoked"), store.validateAccessToken(tokens.accessToken, NOW))
    }

    @Test fun clientNameDropsBidiControls() {
        assertEquals("abcdef", ClientMetadataLimits.cleanName("abc\u202Edef\u2066\u200F"))
    }

    @Test fun clientNameKeepsJoiners() {
        val name = "a\u200Cb\u200Dc"
        assertEquals(name, ClientMetadataLimits.cleanName(name))
    }

    @Test fun pkceRejectsNonAsciiVerifier() {
        val verifier = "\u00E9".repeat(43)
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)

        assertFalse(Pkce.verify(verifier, challenge))
    }

    @Test fun codeChallengeRejectsNonAscii() {
        assertFalse(OAuthStore.isValidCodeChallenge("\u00E9".repeat(43)))
    }

    private companion object {
        const val NOW = 1_000_000L
    }
}
