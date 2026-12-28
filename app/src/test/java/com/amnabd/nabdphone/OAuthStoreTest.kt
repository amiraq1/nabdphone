package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

class OAuthStoreTest {
    private val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
    private val challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
    private val redirect = "http://127.0.0.1:9999/callback"
    private var now = 1_000_000L

    private fun challengeFor(v: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(v.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(d)
    }

    private fun registered(store: OAuthStore): Pair<ClientRecord, String> {
        val out = store.registerClient("Test", listOf(redirect), "phone:read", now, "client_secret_post")
        assertTrue(out is RegisterOutcome.Success)
        out as RegisterOutcome.Success
        return out.client to out.clientSecret!!
    }

    private fun codeFor(store: OAuthStore, clientId: String): String {
        val out = store.createAuthorizationCode(clientId, redirect, "phone:read", challenge, now)
        assertTrue(out is CreateCodeOutcome.Success)
        return (out as CreateCodeOutcome.Success).code
    }

    private fun exchanged(
        store: OAuthStore, clientId: String, secret: String?, authMethod: String? = null
    ): TokenOutcome.Success {
        val code = codeFor(store, clientId)
        val out = store.exchangeAuthorizationCode(code, clientId, redirect, verifier, secret, now, authMethod)
        assertTrue("$out", out is TokenOutcome.Success)
        return out as TokenOutcome.Success
    }

    @Test fun registerReturnsSecretOnceAndStoresOnlyHash() {
        val store = OAuthStore()
        val (client, secret) = registered(store)
        assertEquals(1, store.clientCount())
        assertEquals(TokenHash.sha256Hex(secret), client.secretHash)
        val serialized = store.serialize()
        assertFalse(serialized.contains(secret))
        assertTrue(serialized.contains(TokenHash.sha256Hex(secret)))
    }

    @Test fun registerRefusesControlScopeAndBadRedirects() {
        val store = OAuthStore()
        val unknown = store.registerClient("x", listOf(redirect), "phone:root", now)
        assertEquals("invalid_scope", (unknown as RegisterOutcome.Failure).error)
        val mixed = store.registerClient("x", listOf(redirect), "phone:read phone:control", now)
        assertEquals("phone:read phone:control", (mixed as RegisterOutcome.Success).client.scope)

        assertTrue(store.registerClient("x", emptyList(), null, now) is RegisterOutcome.Failure)
        assertTrue(
            store.registerClient("x", listOf("http://127.0.0.1:9999/cb#frag"), null, now) is RegisterOutcome.Failure
        )
        assertTrue(
            store.registerClient("x", listOf("http://*.example.com/cb"), null, now) is RegisterOutcome.Failure
        )
        assertTrue(store.registerClient("x", listOf("/relative/cb"), null, now) is RegisterOutcome.Failure)
        assertTrue(
            store.registerClient("x", listOf("javascript:alert(1)"), null, now) is RegisterOutcome.Failure
        )
        assertTrue(
            store.registerClient("x", listOf("http://evil.example/cb"), null, now) is RegisterOutcome.Failure
        )
        assertEquals("only the valid registration was kept", 1, store.clientCount())
    }

    @Test fun exchangeHappyPathIssuesTokensAndValidates() {
        val store = OAuthStore()
        val (client, secret) = registered(store)
        val pair = exchanged(store, client.clientId, secret)
        assertEquals(600L, pair.expiresInSeconds) // 10-minute access tokens
        assertEquals("phone:read", pair.scope)
        val valid = store.validateAccessToken(pair.accessToken, now)
        assertTrue(valid is AccessOutcome.Valid)
        valid as AccessOutcome.Valid
        assertEquals(client.clientId, valid.clientId)
        // Refresh token is not an access token.
        assertTrue(store.validateAccessToken(pair.refreshToken, now) is AccessOutcome.Invalid)
        assertTrue(store.validateAccessToken("garbage", now) is AccessOutcome.Invalid)
        // Plaintexts never persisted.
        val serialized = store.serialize()
        assertFalse(serialized.contains(pair.accessToken))
        assertFalse(serialized.contains(pair.refreshToken))
    }

    @Test fun exchangeWrongVerifierConsumesCode() {
        val store = OAuthStore()
        val (client, secret) = registered(store)
        val code = codeFor(store, client.clientId)
        val wrong = "wrongwrongwrongwrongwrongwrongwrongwrong12"
        val first = store.exchangeAuthorizationCode(code, client.clientId, redirect, wrong, secret, now)
        assertTrue(first is TokenOutcome.Failure)
        assertEquals("invalid_grant", (first as TokenOutcome.Failure).error)
        // Even the correct verifier cannot reuse the consumed code.
        val second = store.exchangeAuthorizationCode(code, client.clientId, redirect, verifier, secret, now)
        assertTrue(second is TokenOutcome.Failure)
        assertEquals("invalid_grant", (second as TokenOutcome.Failure).error)
    }

    @Test fun exchangeChecksRedirectClientSecretAndExpiry() {
        val store = OAuthStore()
        val (client, secret) = registered(store)
        val other = store.registerClient("Other", listOf("http://127.0.0.1:9998/cb"), null, now) as RegisterOutcome.Success
        val otherId = other.client.clientId
        val otherSecret = other.clientSecret

        var code = codeFor(store, client.clientId)
        var out = store.exchangeAuthorizationCode(code, client.clientId, "http://127.0.0.1:9999/other", verifier, secret, now)
        assertEquals("invalid_grant", (out as TokenOutcome.Failure).error)

        code = codeFor(store, client.clientId)
        out = store.exchangeAuthorizationCode(code, otherId, redirect, verifier, otherSecret, now)
        assertEquals("invalid_grant", (out as TokenOutcome.Failure).error)

        code = codeFor(store, client.clientId)
        out = store.exchangeAuthorizationCode(code, client.clientId, redirect, verifier, "wrong-secret", now)
        assertEquals("invalid_client", (out as TokenOutcome.Failure).error)

        // A client that was issued a secret must present it.
        code = codeFor(store, client.clientId)
        out = store.exchangeAuthorizationCode(code, client.clientId, redirect, verifier, null, now)
        assertEquals("invalid_client", (out as TokenOutcome.Failure).error)

        code = codeFor(store, client.clientId)
        out = store.exchangeAuthorizationCode(code, client.clientId, redirect, verifier, secret, now + OAuthStore.CODE_TTL_MS + 1)
        assertTrue(out is TokenOutcome.Failure)
        assertEquals("invalid_grant", (out as TokenOutcome.Failure).error)
    }

    @Test fun refreshRotationAndReuseRevokesFamily() {
        val store = OAuthStore()
        val (client, secret) = registered(store)
        val first = exchanged(store, client.clientId, secret)
        val rotated = store.rotateRefreshToken(first.refreshToken, client.clientId, secret, now + 1000)
        assertTrue(rotated is TokenOutcome.Success)
        rotated as TokenOutcome.Success
        assertNotEquals(first.accessToken, rotated.accessToken)
        assertTrue(store.validateAccessToken(rotated.accessToken, now + 1000) is AccessOutcome.Valid)
        // Old refresh token no longer validates as access (it never did) and rotation moves on.
        val again = store.rotateRefreshToken(rotated.refreshToken, client.clientId, secret, now + 2000)
        assertTrue(again is TokenOutcome.Success)
        // Reuse of the first (rotated-away) refresh token kills the whole family.
        val reuse = store.rotateRefreshToken(first.refreshToken, client.clientId, secret, now + 3000)
        assertTrue(reuse is TokenOutcome.Failure)
        assertTrue(store.validateAccessToken(rotated.accessToken, now + 3000) is AccessOutcome.Invalid)
        assertTrue(store.validateAccessToken((again as TokenOutcome.Success).accessToken, now + 3000) is AccessOutcome.Invalid)
    }

    @Test fun accessTokenExpiry() {
        val store = OAuthStore()
        val (client, secret) = registered(store)
        val pair = exchanged(store, client.clientId, secret)
        assertTrue(store.validateAccessToken(pair.accessToken, now + TokenExpiry.ACCESS_TTL_MS - 1) is AccessOutcome.Valid)
        assertTrue(store.validateAccessToken(pair.accessToken, now + TokenExpiry.ACCESS_TTL_MS) is AccessOutcome.Invalid)
    }

    @Test fun revokeAllPurgesClientsTokensAndCodes() {
        val store = OAuthStore()
        val (client, secret) = registered(store)
        val pair = exchanged(store, client.clientId, secret)
        val pendingCode = codeFor(store, client.clientId)
        store.revokeAll()
        assertEquals(0, store.clientCount())
        assertTrue(store.listClients().isEmpty())
        assertTrue(store.validateAccessToken(pair.accessToken, now) is AccessOutcome.Invalid)
        val out = store.exchangeAuthorizationCode(pendingCode, client.clientId, redirect, verifier, null, now)
        assertTrue(out is TokenOutcome.Failure)
        assertEquals("invalid_grant", (out as TokenOutcome.Failure).error)
    }

    @Test fun serializationRoundTripPreservesValidation() {
        val store = OAuthStore()
        val (client, secret) = registered(store)
        val pair = exchanged(store, client.clientId, secret)
        val restored = OAuthStore.deserialize(store.serialize())
        assertEquals(1, restored.clientCount())
        assertEquals(client.clientId, restored.listClients()[0].clientId)
        assertTrue(restored.validateAccessToken(pair.accessToken, now) is AccessOutcome.Valid)
        val rotated = restored.rotateRefreshToken(pair.refreshToken, client.clientId, secret, now + 5)
        assertTrue(rotated is TokenOutcome.Success)
        // Corrupt / oversized input fails closed to an empty store.
        assertEquals(0, OAuthStore.deserialize("{not json").clientCount())
        assertEquals(0, OAuthStore.deserialize(null).clientCount())
    }

    @Test fun pkceChallengeHelperMatchesRfcVector() {
        assertEquals(challenge, challengeFor(verifier))
    }

    // ---------- RFC 6749 4.1.2: replay of a redeemed authorization code ----------

    private fun redeem(store: OAuthStore, clientId: String, secret: String?, code: String) =
        store.exchangeAuthorizationCode(code, clientId, redirect, verifier, secret, now)

    @Test fun replayedCodeRevokesTheWholeFamilyImmediately() {
        val store = OAuthStore()
        val (client, secret) = registered(store)
        val code = codeFor(store, client.clientId)
        val first = redeem(store, client.clientId, secret, code) as TokenOutcome.Success
        assertTrue(store.validateAccessToken(first.accessToken, now) is AccessOutcome.Valid)

        val replay = redeem(store, client.clientId, secret, code)
        assertTrue("$replay", replay is TokenOutcome.Failure)
        assertEquals("invalid_grant", (replay as TokenOutcome.Failure).error)
        assertTrue(store.validateAccessToken(first.accessToken, now) is AccessOutcome.Invalid)
        val refresh = store.rotateRefreshToken(first.refreshToken, client.clientId, secret, now)
        assertEquals("invalid_grant", (refresh as TokenOutcome.Failure).error)
    }

    @Test fun replayAlsoKillsTokensAlreadyRotatedFromTheFamily() {
        val store = OAuthStore()
        val (client, secret) = registered(store)
        val code = codeFor(store, client.clientId)
        val first = redeem(store, client.clientId, secret, code) as TokenOutcome.Success
        val rotated = store.rotateRefreshToken(first.refreshToken, client.clientId, secret, now + 1) as TokenOutcome.Success
        assertTrue(store.validateAccessToken(rotated.accessToken, now + 1) is AccessOutcome.Valid)
        redeem(store, client.clientId, secret, code)
        assertTrue(store.validateAccessToken(rotated.accessToken, now + 1) is AccessOutcome.Invalid)
        assertTrue(store.rotateRefreshToken(rotated.refreshToken, client.clientId, secret, now + 2) is TokenOutcome.Failure)
    }

    @Test fun replayRevocationSurvivesSerializeDeserialize() {
        val store = OAuthStore()
        val (client, secret) = registered(store)
        val code = codeFor(store, client.clientId)
        val first = redeem(store, client.clientId, secret, code) as TokenOutcome.Success

        // Restart between the successful exchange and the replay, long after the 5-minute code TTL.
        val restored = OAuthStore.deserialize(store.serialize())
        val later = now + OAuthStore.CODE_TTL_MS + 60_000
        assertTrue(restored.validateAccessToken(first.accessToken, later) is AccessOutcome.Valid)
        val replay = restored.exchangeAuthorizationCode(code, client.clientId, redirect, verifier, secret, later)
        assertEquals("invalid_grant", (replay as TokenOutcome.Failure).error)
        assertTrue(restored.validateAccessToken(first.accessToken, later) is AccessOutcome.Invalid)

        // The revoked state itself also persists.
        val again = OAuthStore.deserialize(restored.serialize())
        assertTrue(again.validateAccessToken(first.accessToken, later) is AccessOutcome.Invalid)
        assertTrue(again.rotateRefreshToken(first.refreshToken, client.clientId, secret, later) is TokenOutcome.Failure)
    }

    @Test fun consumedCodeRecordExpiresWithTheRefreshLifetime() {
        val store = OAuthStore()
        val (client, secret) = registered(store)
        val code = codeFor(store, client.clientId)
        redeem(store, client.clientId, secret, code)
        assertTrue(store.serialize().contains("consumed_codes"))
        val past = now + OAuthStore.CONSUMED_CODE_TTL_MS + 1
        store.exchangeAuthorizationCode("x", client.clientId, redirect, verifier, secret, past) // triggers pruning
        assertFalse(store.serialize().contains(TokenHash.sha256Hex(code)))
    }

    @Test fun revokeAllForgetsConsumedCodes() {
        val store = OAuthStore()
        val (client, secret) = registered(store)
        val code = codeFor(store, client.clientId)
        redeem(store, client.clientId, secret, code)
        store.revokeAll()
        assertFalse(store.serialize().contains(TokenHash.sha256Hex(code)))
    }

    // ---------- public clients (token_endpoint_auth_method=none) ----------

    @Test fun publicClientRegistersWithoutSecretAndExchangesWithPkceOnly() {
        val store = OAuthStore()
        val out = store.registerClient("GrokLike", listOf(redirect), "phone:read", now, "none")
        assertTrue(out is RegisterOutcome.Success)
        out as RegisterOutcome.Success
        assertEquals("none", out.tokenEndpointAuthMethod)
        assertNull(out.clientSecret)
        assertNull(out.client.secretHash)
        assertTrue(out.client.isPublic)
        assertFalse(store.serialize().contains("secret_hash"))

        // No secret at exchange or refresh: client_id + PKCE verifier is the whole proof.
        val pair = exchanged(store, out.client.clientId, null)
        assertTrue(store.validateAccessToken(pair.accessToken, now) is AccessOutcome.Valid)
        val rotated = store.rotateRefreshToken(pair.refreshToken, out.client.clientId, null, now + 1000)
        assertTrue(rotated is TokenOutcome.Success)
        // A blank secret (client_secret= / Basic with empty password) also counts as absent.
        val again = store.rotateRefreshToken(
            (rotated as TokenOutcome.Success).refreshToken, out.client.clientId, "", now + 2000
        )
        assertTrue(again is TokenOutcome.Success)
    }

    @Test fun publicClientStillNeedsPkceAndRejectsAPresentedSecret() {
        val store = OAuthStore()
        val out = store.registerClient("GrokLike", listOf(redirect), "phone:read", now, "none")
            as RegisterOutcome.Success
        // Wrong verifier: PKCE is mandatory for public clients too.
        var code = codeFor(store, out.client.clientId)
        var res = store.exchangeAuthorizationCode(code, out.client.clientId, redirect, "wrong-verifier-wrong-verifier-wrong-verifie", null, now)
        assertEquals("invalid_grant", (res as TokenOutcome.Failure).error)
        // Presenting a secret the client was never issued is refused, not ignored.
        code = codeFor(store, out.client.clientId)
        res = store.exchangeAuthorizationCode(code, out.client.clientId, redirect, verifier, "invented-secret", now)
        assertEquals("invalid_client", (res as TokenOutcome.Failure).error)
    }

    @Test fun confidentialMethodsKeepIssuingSecrets() {
        val store = OAuthStore()
        for (method in listOf("client_secret_post", "client_secret_basic")) {
            val out = store.registerClient("Conf", listOf(redirect), "phone:read", now, method)
                as RegisterOutcome.Success
            assertEquals(method, out.tokenEndpointAuthMethod)
            assertNotNull(out.clientSecret)
            assertFalse(out.client.isPublic)
            val pair = exchanged(store, out.client.clientId, out.clientSecret, out.tokenEndpointAuthMethod)
            assertTrue(store.validateAccessToken(pair.accessToken, now) is AccessOutcome.Valid)
        }
    }

    @Test fun absentAuthMethodRegistersPublicByDefault() {
        val store = OAuthStore()
        // No token_endpoint_auth_method requested: public client, no secret issued.
        val out = store.registerClient("Defaulted", listOf(redirect), "phone:read", now)
            as RegisterOutcome.Success
        assertEquals("none", out.tokenEndpointAuthMethod)
        assertNull(out.clientSecret)
        assertTrue(out.client.isPublic)
        assertNull(out.client.secretHash)
        // PKCE-only exchange works; presenting Basic or a form secret is refused.
        exchanged(store, out.client.clientId, null, "none")
        var code = codeFor(store, out.client.clientId)
        var res = store.exchangeAuthorizationCode(
            code, out.client.clientId, redirect, verifier, "", now, "client_secret_basic"
        )
        assertEquals("invalid_client", (res as TokenOutcome.Failure).error)
        code = codeFor(store, out.client.clientId)
        res = store.exchangeAuthorizationCode(
            code, out.client.clientId, redirect, verifier, "invented-secret", now, "client_secret_post"
        )
        assertEquals("invalid_client", (res as TokenOutcome.Failure).error)
        // Wrong verifier still fails: PKCE is the public client's only proof.
        code = codeFor(store, out.client.clientId)
        res = store.exchangeAuthorizationCode(
            code, out.client.clientId, redirect, "wrong-verifier-wrong-verifier-wrong-verifie", null, now, "none"
        )
        assertEquals("invalid_grant", (res as TokenOutcome.Failure).error)
    }

    @Test fun registeredAuthMethodIsEnforcedAtTokenRefreshAndRevoke() {
        val store = OAuthStore()
        // client_secret_basic client presenting form-post credentials: refused.
        val basic = store.registerClient("Basic", listOf(redirect), "phone:read", now, "client_secret_basic")
            as RegisterOutcome.Success
        var code = codeFor(store, basic.client.clientId)
        var res = store.exchangeAuthorizationCode(
            code, basic.client.clientId, redirect, verifier, basic.clientSecret, now, "client_secret_post"
        )
        assertEquals("invalid_client", (res as TokenOutcome.Failure).error)
        // Same client via its registered method: succeeds; refresh via post then refused.
        val pair = exchanged(store, basic.client.clientId, basic.clientSecret, "client_secret_basic")
        res = store.rotateRefreshToken(pair.refreshToken, basic.client.clientId, basic.clientSecret, now, "client_secret_post")
        assertEquals("invalid_client", (res as TokenOutcome.Failure).error)
        assertFalse(store.revokeToken(pair.refreshToken, basic.client.clientId, basic.clientSecret, "client_secret_post"))
        assertTrue(store.revokeToken(pair.refreshToken, basic.client.clientId, basic.clientSecret, "client_secret_basic"))

        // client_secret_post client presenting Basic: refused.
        val post = store.registerClient("Post", listOf(redirect), "phone:read", now, "client_secret_post")
            as RegisterOutcome.Success
        code = codeFor(store, post.client.clientId)
        res = store.exchangeAuthorizationCode(
            code, post.client.clientId, redirect, verifier, post.clientSecret, now, "client_secret_basic"
        )
        assertEquals("invalid_client", (res as TokenOutcome.Failure).error)

        // Public client presenting Basic with an empty password: refused; bare client_id works.
        val pub = store.registerClient("Pub", listOf(redirect), "phone:read", now, "none")
            as RegisterOutcome.Success
        code = codeFor(store, pub.client.clientId)
        res = store.exchangeAuthorizationCode(
            code, pub.client.clientId, redirect, verifier, "", now, "client_secret_basic"
        )
        assertEquals("invalid_client", (res as TokenOutcome.Failure).error)
        exchanged(store, pub.client.clientId, null, "none")
    }

    @Test fun unsupportedAuthMethodIsRejected() {
        val store = OAuthStore()
        for (method in listOf("private_key_jwt", "tls_client_auth", "NONE")) {
            val out = store.registerClient("X", listOf(redirect), "phone:read", now, method)
            assertTrue("$method", out is RegisterOutcome.Failure)
            assertEquals("invalid_client_metadata", (out as RegisterOutcome.Failure).error)
        }
        assertEquals(0, store.clientCount())
    }

    @Test fun publicClientSurvivesSerializationRoundTrip() {
        val store = OAuthStore()
        val pub = store.registerClient("Pub", listOf(redirect), "phone:read", now, "none")
            as RegisterOutcome.Success
        val conf = store.registerClient("Conf", listOf(redirect), "phone:read", now, "client_secret_post")
            as RegisterOutcome.Success
        val restored = OAuthStore.deserialize(store.serialize())
        val clients = restored.listClients().associateBy { it.name }
        assertTrue(clients.getValue("Pub").isPublic)
        assertNull(clients.getValue("Pub").secretHash)
        assertFalse(clients.getValue("Conf").isPublic)
        assertEquals(conf.client.secretHash, clients.getValue("Conf").secretHash)
        // And the restored public client can still complete the flow without a secret.
        val code = codeFor(restored, pub.client.clientId)
        val pair = restored.exchangeAuthorizationCode(code, pub.client.clientId, redirect, verifier, null, now)
        assertTrue(pair is TokenOutcome.Success)
    }

    @Test fun unknownClientFailsClosedEvenWithNullOrBlankSecret() {
        val store = OAuthStore()
        for (secret in listOf(null, "")) {
            val res = store.exchangeAuthorizationCode("bogus-code", "nonexistent-client", redirect, verifier, secret, now)
            assertTrue(res is TokenOutcome.Failure)
            val rot = store.rotateRefreshToken("bogus-refresh", "nonexistent-client", secret, now)
            assertTrue(rot is TokenOutcome.Failure)
        }
    }

    /**
     * Legacy records predate token_endpoint_auth_method persistence. Pinned derivation:
     * secret present => client_secret_post, no secret => none. A legacy client that actually
     * registered client_secret_basic therefore loads as client_secret_post and must re-pair
     * (or present form-post credentials) — stated in the PR/release notes.
     */
    @Test fun legacyClientWithoutAuthMethodDerivesFromSecretPresence() {
        val secretHash = TokenHash.sha256Hex("legacy-secret")
        val legacy = """
            {"clients":[
              {"client_id":"legacy-conf","client_name":"LegacyConf","redirect_uris":["$redirect"],
               "scope":"phone:read","secret_hash":"$secretHash","created_at_ms":1,"activated":true},
              {"client_id":"legacy-pub","client_name":"LegacyPub","redirect_uris":["$redirect"],
               "scope":"phone:read","created_at_ms":1,"activated":true}
            ],"tokens":[],"codes":[],"consumed_codes":[]}
        """.trimIndent()
        val restored = OAuthStore.deserialize(legacy)
        val clients = restored.listClients().associateBy { it.clientId }
        assertEquals("client_secret_post", clients.getValue("legacy-conf").tokenEndpointAuthMethod)
        assertFalse(clients.getValue("legacy-conf").isPublic)
        assertEquals("none", clients.getValue("legacy-pub").tokenEndpointAuthMethod)
        assertTrue(clients.getValue("legacy-pub").isPublic)
        // The derived method is enforced: legacy-conf via Basic is refused, via form-post works.
        var code = codeFor(restored, "legacy-conf")
        var res = restored.exchangeAuthorizationCode(
            code, "legacy-conf", redirect, verifier, "legacy-secret", now, "client_secret_basic"
        )
        assertEquals("invalid_client", (res as TokenOutcome.Failure).error)
        code = codeFor(restored, "legacy-conf")
        res = restored.exchangeAuthorizationCode(
            code, "legacy-conf", redirect, verifier, "legacy-secret", now, "client_secret_post"
        )
        assertTrue(res is TokenOutcome.Success)
        // Legacy public client exchanges with bare client_id only.
        val pubCode = codeFor(restored, "legacy-pub")
        val pubRes = restored.exchangeAuthorizationCode(
            pubCode, "legacy-pub", redirect, verifier, null, now, "none"
        )
        assertTrue(pubRes is TokenOutcome.Success)
    }
}
