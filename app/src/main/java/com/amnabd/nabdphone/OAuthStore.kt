package com.amnabd.nabdphone

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

/**
 * Pure OAuth store (no Android imports): dynamic clients, authorization codes and
 * access/refresh tokens. Plaintext secrets (client_secret, codes, tokens) are
 * generated, returned exactly once to the caller, and NEVER retained: only their
 * SHA-256 hashes are stored here (and only hashes are serialized for persistence).
 */

data class ClientRecord(
    val clientId: String,
    val name: String,
    val redirectUris: List<String>,
    val scope: String,
    val secretHash: String?,
    val createdAtMs: Long,
    /** False until the client completes one authorization-code exchange; unactivated clients are pruned. */
    val activated: Boolean = true,
    /** The RFC 7591 method this client registered with; enforced at token/refresh/revoke. */
    val tokenEndpointAuthMethod: String = "client_secret_post"
) {
    /** A public client (token_endpoint_auth_method=none) has no secret; PKCE is its only proof. */
    val isPublic: Boolean get() = tokenEndpointAuthMethod == "none"
}

data class TokenRecord(
    val tokenHash: String,
    val clientId: String,
    val scope: String,
    val kind: String, // "access" | "refresh"
    val issuedAtMs: Long,
    val expiresAtMs: Long,
    val familyId: String,
    val revoked: Boolean = false,
    val replacedByHash: String? = null
)

data class ConsumedCode(val codeHash: String, val familyId: String, val expiresAtMs: Long)

data class CodeRecord(
    val codeHash: String,
    val clientId: String,
    val redirectUri: String,
    val scope: String,
    val codeChallenge: String,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
    val used: Boolean = false,
    /** Pairing session that approved this code; exchange re-validates it against the live session. */
    val pairingSessionId: String? = null
)

sealed interface RegisterOutcome {
    /** [clientSecret] is null for a public client; [tokenEndpointAuthMethod] is the method actually issued. */
    data class Success(
        val client: ClientRecord,
        val clientSecret: String?,
        val tokenEndpointAuthMethod: String
    ) : RegisterOutcome
    data class Failure(val error: String, val description: String) : RegisterOutcome
}

sealed interface TokenOutcome {
    data class Success(
        val accessToken: String,
        val refreshToken: String,
        val clientId: String,
        val scope: String,
        val expiresInSeconds: Long
    ) : TokenOutcome

    data class Failure(val error: String, val description: String) : TokenOutcome
}

sealed interface AccessOutcome {
    data class Valid(val clientId: String, val scope: String, val expiresAtMs: Long) : AccessOutcome
    data class Invalid(val reason: String) : AccessOutcome
}

sealed interface CreateCodeOutcome {
    data class Success(val code: String) : CreateCodeOutcome
    data class Failure(val error: String, val description: String) : CreateCodeOutcome
}

sealed interface PairingCheck {
    object Ok : PairingCheck
    object Invalid : PairingCheck

    /** No active code: it expired, was already used, or was invalidated by Revoke All. */
    object Expired : PairingCheck
    /** There is no readable pairing code (never generated, or it could not be decrypted). */
    object Unavailable : PairingCheck

    /** The correct code, but another client already claimed this pairing session. */
    object Conflict : PairingCheck

    /** The claim could not be persisted; approval is refused fail-closed, no code is issued. */
    object StorageFailed : PairingCheck
    data class Locked(val retryAfterMs: Long) : PairingCheck
}

/** Outcome of the atomic pairing-approval step: refused check, or a created authorization code. */
sealed interface PairingApproval {
    data class Refused(val check: PairingCheck) : PairingApproval
    data class Created(val outcome: CreateCodeOutcome) : PairingApproval
}

/** Bounds on dynamic client registration data (RFC 7591 metadata is attacker-supplied and shown on the consent page). */
object ClientMetadataLimits {
    const val MAX_NAME = 64
    const val MAX_REDIRECT_URIS = 4

    /** Drops control characters (including line and paragraph separators) and surrounding whitespace. */
    fun cleanName(raw: String?): String {
        if (raw == null) return ""
        val sb = StringBuilder(minOf(raw.length, MAX_NAME + 1))
        for (c in raw) {
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029' || isBidiControl(c)) continue
            sb.append(c)
            if (sb.length > 100_000) break
        }
        return sb.toString().trim()
    }

    /** Direction overrides can visually disguise a name on the consent page. ZWJ/ZWNJ are kept. */
    private fun isBidiControl(c: Char): Boolean =
        c == '\u061C' || c == '\u200E' || c == '\u200F' ||
            c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069'

    /** Returns an error description when the metadata is over a limit, else null. */
    fun violation(cleanedName: String, redirectUriCount: Int): String? = when {
        cleanedName.length > MAX_NAME -> "client_name must be at most $MAX_NAME characters"
        redirectUriCount > MAX_REDIRECT_URIS -> "at most $MAX_REDIRECT_URIS redirect_uris are allowed"
        else -> null
    }
}

/** Who is calling a tool and with which scopes (needed by control tools and approval cards). */
data class CallContext(val clientId: String, val scopes: Set<String>)

/**
 * Result of one tool call. [imageJpegBase64] is set only for a successful screenshot; it is returned to
 * the client as MCP image content (image/jpeg) and never as text. Refusals and failures carry no image.
 */
data class ToolOutcome(
    val isError: Boolean,
    val text: String,
    val logResult: String,
    val imageJpegBase64: String? = null
)

/** Auth surface the HTTP router needs. Implemented by OAuthStore (in-memory) and
 * by PersistentOAuthStore (SharedPreferences-backed) on Android. */
interface OAuthPort {
    /**
     * [tokenEndpointAuthMethod] is the RFC 7591 method the client asked for: "none" registers a
     * public client (no secret, PKCE mandatory as for every client here), "client_secret_post" /
     * "client_secret_basic" / null register a confidential client. Anything else is refused.
     * Many MCP clients only implement the public flow, so ignoring a "none" request and issuing a
     * secret they never present makes pairing fail after consent with invalid_client.
     */
    fun registerClient(
        name: String?, redirectUris: List<String>, scope: String?, nowMs: Long,
        tokenEndpointAuthMethod: String? = null
    ): RegisterOutcome
    fun createAuthorizationCode(
        clientId: String, redirectUri: String, scope: String, codeChallenge: String, nowMs: Long,
        pairingSessionId: String? = null
    ): CreateCodeOutcome

    /**
     * [clientAuthMethod] is how the client actually authenticated on this request
     * ("none" / "client_secret_post" / "client_secret_basic"); it must equal the method the
     * client registered with. Null (direct internal callers) infers from secret presence.
     */
    fun exchangeAuthorizationCode(
        code: String, clientId: String?, redirectUri: String?, codeVerifier: String?,
        clientSecret: String?, nowMs: Long, clientAuthMethod: String? = null
    ): TokenOutcome

    fun rotateRefreshToken(
        refreshToken: String, clientId: String?, clientSecret: String?, nowMs: Long,
        clientAuthMethod: String? = null
    ): TokenOutcome

    fun validateAccessToken(token: String, nowMs: Long): AccessOutcome
    fun revokeToken(
        token: String, clientId: String?, clientSecret: String?, clientAuthMethod: String? = null
    ): Boolean

    /** Pairing session that approved [code], or null when unknown/unbound. */
    fun authorizationCodePairingSession(code: String): String? = null

    /** Drops one pending authorization code (stale-session exchange attempt). */
    fun invalidateAuthorizationCode(code: String) {}

    /**
     * Drops every unconsumed authorization code. Called when a claimed pairing completes, so a
     * code issued to any other client during the window can never be exchanged afterwards.
     * Consumed-code replay records are kept.
     */
    fun invalidatePendingAuthorizationCodes() {}
    fun revokeAll()
    fun listClients(): List<ClientRecord>
    fun clientCount(): Int
}

/** Everything the HTTP/MCP router needs from the host application. */
interface BridgeBackend : OAuthPort {
    /**
     * Verifies the pairing code for [clientId]. The first correct presentation claims the
     * pairing session for that client (see PairingClaim); the same client may re-present it
     * to retry a failed token exchange, a different client gets [PairingCheck.Conflict].
     */
    fun checkPairingCode(code: String, clientId: String, nowMs: Long): PairingCheck

    /** True only while the user-opened pairing window is open (and not paused). */
    fun isPairingWindowOpen(nowMs: Long): Boolean

    /**
     * Exchanges an authorization code and, when tokens are issued to the client that claimed
     * the live pairing session, completes that session (burn pairing code, close window,
     * invalidate other pending codes) as ONE atomic step. Consent approval alone burns
     * nothing, so a client whose token exchange fails can retry inside the same window
     * instead of hitting pairing_closed; but exchange and completion must not be separable,
     * or two concurrent exchanges could both succeed before invalidation runs.
     * Default: plain exchange, nothing to complete (simple test fakes).
     */
    fun exchangeAuthorizationCodeAndCompletePairing(
        code: String, clientId: String?, redirectUri: String?, codeVerifier: String?,
        clientSecret: String?, nowMs: Long, clientAuthMethod: String? = null
    ): TokenOutcome =
        exchangeAuthorizationCode(code, clientId, redirectUri, codeVerifier, clientSecret, nowMs, clientAuthMethod)

    /**
     * Pairing-code check + claim + authorization-code creation as ONE atomic step, with the
     * code bound to the live pairing session. Splitting check and creation lets a «رمز جديد» /
     * Pause / Revoke All land between them and still mint a code from the cancelled session.
     * Default (simple fakes): sequential check then create, unbound.
     */
    fun approvePairingAndCreateCode(
        pairingCode: String, clientId: String, redirectUri: String, scope: String,
        codeChallenge: String, nowMs: Long
    ): PairingApproval = when (val check = checkPairingCode(pairingCode, clientId, nowMs)) {
        is PairingCheck.Ok ->
            PairingApproval.Created(createAuthorizationCode(clientId, redirectUri, scope, codeChallenge, nowMs))
        else -> PairingApproval.Refused(check)
    }
    fun isPaused(): Boolean
    fun callTool(name: String, arguments: JSONObject?): ToolOutcome

    /** Variant that knows who is calling and what the token allows. Implementations that need it override this. */
    fun callTool(name: String, arguments: JSONObject?, call: CallContext): ToolOutcome = callTool(name, arguments)
    fun logOperation(tool: String, clientId: String, result: String)
}

class OAuthStore private constructor(
    private val clients: MutableMap<String, ClientRecord>,
    private val tokens: MutableMap<String, TokenRecord>,
    private val codes: MutableMap<String, CodeRecord>,
    /** Hashes of authorization codes that were successfully exchanged, with the token family they produced. */
    private val consumed: MutableMap<String, ConsumedCode> = linkedMapOf()
) : OAuthPort {

    constructor() : this(linkedMapOf(), linkedMapOf(), linkedMapOf(), linkedMapOf())

    private val random = SecureRandom()

    private fun randomToken(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun pruneExpired(nowMs: Long) {
        val codeIt = codes.values.iterator()
        while (codeIt.hasNext()) if (nowMs >= codeIt.next().expiresAtMs) codeIt.remove()
        val consumedIt = consumed.values.iterator()
        while (consumedIt.hasNext()) if (nowMs >= consumedIt.next().expiresAtMs) consumedIt.remove()
        val tokenIt = tokens.values.iterator()
        while (tokenIt.hasNext()) if (nowMs >= tokenIt.next().expiresAtMs) tokenIt.remove()
        // Dynamic registrations that never completed authorization must not hold a slot forever.
        val clientIt = clients.values.iterator()
        while (clientIt.hasNext()) {
            val c = clientIt.next()
            if (!c.activated && nowMs - c.createdAtMs >= UNACTIVATED_CLIENT_TTL_MS) clientIt.remove()
        }
    }

    /**
     * The presented method must equal the registered one: a client_secret_basic client may not
     * authenticate via form post (or vice versa), and a public client may not present Basic
     * with an empty password. [presentedMethod] null infers from secret presence (internal
     * callers); the HTTP router always passes the method it actually observed.
     */
    private fun verifyClientAuth(clientId: String, secret: String?, presentedMethod: String?): Boolean {
        val client = clients[clientId] ?: return false
        val presented = presentedMethod ?: if (secret.isNullOrBlank()) "none" else "client_secret_post"
        if (presented != client.tokenEndpointAuthMethod) return false
        if (client.isPublic) return secret.isNullOrBlank()
        val hash = client.secretHash ?: return false
        if (secret.isNullOrBlank()) return false // a client that was issued a secret must present it
        return TokenHash.equalsHash(secret, hash)
    }

    /** Issues a fresh access+refresh pair in [familyId]; returns (access, refresh, refreshHash). */
    private fun issueTokenPair(clientId: String, scope: String, familyId: String, nowMs: Long): Triple<String, String, String> {
        val access = randomToken()
        tokens[TokenHash.sha256Hex(access)] = TokenRecord(
            tokenHash = TokenHash.sha256Hex(access),
            clientId = clientId, scope = scope, kind = "access",
            issuedAtMs = nowMs, expiresAtMs = nowMs + TokenExpiry.ACCESS_TTL_MS, familyId = familyId
        )
        val refresh = randomToken()
        val refreshHash = TokenHash.sha256Hex(refresh)
        tokens[refreshHash] = TokenRecord(
            tokenHash = refreshHash,
            clientId = clientId, scope = scope, kind = "refresh",
            issuedAtMs = nowMs, expiresAtMs = nowMs + REFRESH_TTL_MS, familyId = familyId
        )
        return Triple(access, refresh, refreshHash)
    }

    private fun revokeFamily(familyId: String) {
        for ((hash, rec) in tokens.entries.toList()) {
            if (rec.familyId == familyId && !rec.revoked) tokens[hash] = rec.copy(revoked = true)
        }
    }

    @Synchronized
    override fun registerClient(
        name: String?, redirectUris: List<String>, scope: String?, nowMs: Long,
        tokenEndpointAuthMethod: String?
    ): RegisterOutcome {
        pruneExpired(nowMs)
        val authMethod = tokenEndpointAuthMethod?.trim()?.takeIf { it.isNotEmpty() }
        if (authMethod != null && authMethod !in SUPPORTED_AUTH_METHODS) {
            return RegisterOutcome.Failure(
                "invalid_client_metadata",
                "unsupported token_endpoint_auth_method"
            )
        }
        if (clients.size >= MAX_CLIENTS) {
            return RegisterOutcome.Failure("invalid_client_metadata", "client limit reached")
        }
        val cleanName = ClientMetadataLimits.cleanName(name)
        ClientMetadataLimits.violation(cleanName, redirectUris.size)?.let {
            return RegisterOutcome.Failure("invalid_client_metadata", it)
        }
        if (redirectUris.isEmpty()) {
            return RegisterOutcome.Failure("invalid_redirect_uri", "redirect_uris must not be empty")
        }
        for (uri in redirectUris) {
            if (!isValidRedirectUri(uri)) {
                return RegisterOutcome.Failure("invalid_redirect_uri", "invalid redirect_uri")
            }
        }
        val requested = Scope.parse(scope)
        val effective = Scope.withRead(requested)
        Scope.validate(effective)?.let {
            return RegisterOutcome.Failure(it, "unsupported scope")
        }
        // Honor "none": a public client gets no secret at all (secretHash stays null, which is
        // also how persistence round-trips the distinction). PKCE S256 remains mandatory for
        // every client in authorize/token, so a public client still proves possession of the
        // verifier. Absent a request the client is public by default (owner decision
        // 2026-12-28): connectors that never ask for a method must not be handed a secret
        // they will never present, which stranded pairing at a paste-the-secret step.
        // Confidential methods remain available when explicitly requested. Legacy stored
        // records keep their pinned derivation in deserialize (secret => client_secret_post).
        val issuedMethod = authMethod ?: "none"
        val secret = if (issuedMethod == "none") null else randomToken()
        val client = ClientRecord(
            clientId = UUID.randomUUID().toString(),
            name = cleanName.ifBlank { "MCP client" },
            redirectUris = redirectUris.distinct(),
            scope = effective.joinToString(" "),
            secretHash = secret?.let { TokenHash.sha256Hex(it) },
            createdAtMs = nowMs,
            activated = false,
            tokenEndpointAuthMethod = issuedMethod
        )
        clients[client.clientId] = client
        return RegisterOutcome.Success(client, secret, issuedMethod)
    }

    @Synchronized
    override fun createAuthorizationCode(
        clientId: String, redirectUri: String, scope: String, codeChallenge: String, nowMs: Long,
        pairingSessionId: String?
    ): CreateCodeOutcome {
        pruneExpired(nowMs)
        val client = clients[clientId]
            ?: return CreateCodeOutcome.Failure("invalid_client", "unknown client")
        if (redirectUri !in client.redirectUris) {
            return CreateCodeOutcome.Failure("invalid_redirect_uri", "redirect_uri is not registered for this client")
        }
        val requested = Scope.parse(scope)
        val effective = Scope.withRead(requested)
        Scope.validate(effective)?.let {
            return CreateCodeOutcome.Failure(it, "unsupported scope")
        }
        // A client can only be granted what it registered for.
        val registered = Scope.parse(client.scope)
        if (effective.any { it !in registered }) {
            return CreateCodeOutcome.Failure("invalid_scope", "scope exceeds the scope the client registered")
        }
        if (!isValidCodeChallenge(codeChallenge)) {
            return CreateCodeOutcome.Failure("invalid_request", "code_challenge must be S256 (43-128 base64url chars)")
        }
        val code = randomToken()
        val hash = TokenHash.sha256Hex(code)
        codes[hash] = CodeRecord(
            codeHash = hash, clientId = clientId, redirectUri = redirectUri,
            scope = effective.joinToString(" "), codeChallenge = codeChallenge,
            issuedAtMs = nowMs, expiresAtMs = nowMs + CODE_TTL_MS,
            pairingSessionId = pairingSessionId
        )
        return CreateCodeOutcome.Success(code)
    }

    @Synchronized
    override fun exchangeAuthorizationCode(
        code: String, clientId: String?, redirectUri: String?, codeVerifier: String?,
        clientSecret: String?, nowMs: Long, clientAuthMethod: String?
    ): TokenOutcome {
        pruneExpired(nowMs)
        if (code.isBlank()) return TokenOutcome.Failure("invalid_request", "code is required")
        val hash = TokenHash.sha256Hex(code)
        // RFC 6749 4.1.2: a code that was already redeemed successfully is a replay. Revoke every token
        // issued from it (the whole family) and refuse. This is checked before the (short-lived) code
        // table because that entry is gone after the exchange.
        consumed[hash]?.let { prior ->
            revokeFamily(prior.familyId)
            return TokenOutcome.Failure("invalid_grant", "code already used")
        }
        val rec = codes[hash] ?: return TokenOutcome.Failure("invalid_grant", "code not found or expired")
        // Consume on any exchange attempt so a leaked/guessed code cannot be retried.
        codes[hash] = rec.copy(used = true)
        if (rec.used) return TokenOutcome.Failure("invalid_grant", "code already used")
        if (clientId.isNullOrBlank()) return TokenOutcome.Failure("invalid_request", "client_id is required")
        val client = clients[clientId] ?: return TokenOutcome.Failure("invalid_client", "unknown client")
        if (!verifyClientAuth(clientId, clientSecret, clientAuthMethod)) {
            return TokenOutcome.Failure("invalid_client", "client authentication failed")
        }
        if (clientId != rec.clientId) return TokenOutcome.Failure("invalid_grant", "code was issued to a different client")
        if (redirectUri.isNullOrBlank()) return TokenOutcome.Failure("invalid_request", "redirect_uri is required")
        if (redirectUri != rec.redirectUri) return TokenOutcome.Failure("invalid_grant", "redirect_uri mismatch")
        if (codeVerifier.isNullOrBlank()) return TokenOutcome.Failure("invalid_request", "code_verifier is required")
        if (!Pkce.verify(codeVerifier, rec.codeChallenge)) {
            return TokenOutcome.Failure("invalid_grant", "PKCE verification failed")
        }
        clients[client.clientId] = client.copy(activated = true)
        val familyId = UUID.randomUUID().toString()
        val (access, refresh, _) = issueTokenPair(rec.clientId, rec.scope, familyId, nowMs)
        consumed[hash] = ConsumedCode(hash, familyId, nowMs + CONSUMED_CODE_TTL_MS)
        while (consumed.size > MAX_CONSUMED) consumed.remove(consumed.keys.first())
        return TokenOutcome.Success(
            accessToken = access, refreshToken = refresh, clientId = client.clientId,
            scope = rec.scope, expiresInSeconds = TokenExpiry.ACCESS_TTL_MS / 1000
        )
    }

    @Synchronized
    override fun rotateRefreshToken(
        refreshToken: String, clientId: String?, clientSecret: String?, nowMs: Long,
        clientAuthMethod: String?
    ): TokenOutcome {
        pruneExpired(nowMs)
        if (refreshToken.isBlank()) return TokenOutcome.Failure("invalid_request", "refresh_token is required")
        val hash = TokenHash.sha256Hex(refreshToken)
        val rec = tokens[hash] ?: return TokenOutcome.Failure("invalid_grant", "refresh token not found or expired")
        if (rec.kind != "refresh") return TokenOutcome.Failure("invalid_grant", "not a refresh token")
        if (clientId.isNullOrBlank()) return TokenOutcome.Failure("invalid_request", "client_id is required")
        clients[clientId] ?: return TokenOutcome.Failure("invalid_client", "unknown client")
        if (!verifyClientAuth(clientId, clientSecret, clientAuthMethod)) {
            return TokenOutcome.Failure("invalid_client", "client authentication failed")
        }
        if (clientId != rec.clientId) return TokenOutcome.Failure("invalid_grant", "refresh token belongs to a different client")
        if (rec.revoked) {
            // Reuse of a rotated refresh token: treat as theft, kill the whole family.
            if (rec.replacedByHash != null) revokeFamily(rec.familyId)
            return TokenOutcome.Failure("invalid_grant", "refresh token revoked")
        }
        val (access, refresh, newRefreshHash) = issueTokenPair(rec.clientId, rec.scope, rec.familyId, nowMs)
        tokens[hash] = rec.copy(revoked = true, replacedByHash = newRefreshHash)
        return TokenOutcome.Success(
            accessToken = access, refreshToken = refresh, clientId = rec.clientId,
            scope = rec.scope, expiresInSeconds = TokenExpiry.ACCESS_TTL_MS / 1000
        )
    }

    @Synchronized
    override fun validateAccessToken(token: String, nowMs: Long): AccessOutcome {
        if (token.isBlank()) return AccessOutcome.Invalid("missing_token")
        val rec = tokens[TokenHash.sha256Hex(token)] ?: return AccessOutcome.Invalid("unknown_token")
        if (rec.kind != "access") return AccessOutcome.Invalid("wrong_token_type")
        if (rec.revoked) return AccessOutcome.Invalid("revoked")
        if (nowMs >= rec.expiresAtMs) return AccessOutcome.Invalid("expired")
        if (rec.clientId !in clients) return AccessOutcome.Invalid("unknown_client")
        if (Scope.READ !in Scope.parse(rec.scope)) return AccessOutcome.Invalid("insufficient_scope")
        return AccessOutcome.Valid(rec.clientId, rec.scope, rec.expiresAtMs)
    }

    @Synchronized
    override fun revokeToken(
        token: String, clientId: String?, clientSecret: String?, clientAuthMethod: String?
    ): Boolean {
        if (token.isBlank()) return false
        val hash = TokenHash.sha256Hex(token)
        val rec = tokens[hash] ?: return false
        if (!clientId.isNullOrBlank() && clientId != rec.clientId) return false
        if (!verifyClientAuth(rec.clientId, clientSecret, clientAuthMethod)) return false
        if (rec.kind == "refresh") revokeFamily(rec.familyId) else tokens[hash] = rec.copy(revoked = true)
        return true
    }

    @Synchronized
    override fun invalidatePendingAuthorizationCodes() {
        codes.clear()
    }

    @Synchronized
    override fun authorizationCodePairingSession(code: String): String? =
        if (code.isBlank()) null else codes[TokenHash.sha256Hex(code)]?.pairingSessionId

    @Synchronized
    override fun invalidateAuthorizationCode(code: String) {
        if (code.isBlank()) return
        val hash = TokenHash.sha256Hex(code)
        codes.remove(hash)
        // A replay after pairing completed never reaches the exchange (the session is gone),
        // so RFC 6749 4.1.2 revocation has to happen on this refusal path too.
        consumed[hash]?.let { revokeFamily(it.familyId) }
    }

    @Synchronized
    override fun revokeAll() {
        clients.clear()
        tokens.clear()
        codes.clear()
        consumed.clear()
    }

    @Synchronized
    override fun listClients(): List<ClientRecord> = clients.values.sortedBy { it.createdAtMs }

    @Synchronized
    override fun clientCount(): Int = clients.size

    /** Drops records that are not needed for security decisions, keeping the stored blob bounded. */
    @Synchronized
    fun pruneForStorage(nowMs: Long) {
        pruneExpired(nowMs)
        tokens.entries.removeAll { (_, t) -> t.revoked && t.kind == "access" }
        codes.entries.removeAll { (_, c) -> c.used }
        while (consumed.size > MAX_CONSUMED) consumed.remove(consumed.keys.first())
        // Cap revoked refresh tokens and total tokens so the serialized blob never approaches 4 MB.
        val revokedRefreshIt = tokens.entries.iterator()
        var revokedRefreshCount = tokens.values.count { it.revoked && it.kind == "refresh" }
        while (revokedRefreshCount > MAX_REVOKED_REFRESH && revokedRefreshIt.hasNext()) {
            val e = revokedRefreshIt.next()
            if (e.value.revoked && e.value.kind == "refresh") {
                revokedRefreshIt.remove()
                revokedRefreshCount--
            }
        }
        while (tokens.size > MAX_TOKENS) tokens.remove(tokens.keys.first())
        while (codes.size > MAX_CODES) codes.remove(codes.keys.first())
    }

    @Synchronized
    fun serialize(): String {
        val root = JSONObject()
        val clientArr = JSONArray()
        for (c in clients.values) {
            val o = JSONObject()
                .put("client_id", c.clientId)
                .put("client_name", c.name)
                .put("redirect_uris", JSONArray().apply { c.redirectUris.forEach { put(it) } })
                .put("scope", c.scope)
                .put("created_at_ms", c.createdAtMs)
                .put("activated", c.activated)
                .put("token_endpoint_auth_method", c.tokenEndpointAuthMethod)
            c.secretHash?.let { o.put("secret_hash", it) }
            clientArr.put(o)
        }
        val tokenArr = JSONArray()
        for (t in tokens.values) {
            val o = JSONObject()
                .put("token_hash", t.tokenHash)
                .put("client_id", t.clientId)
                .put("scope", t.scope)
                .put("kind", t.kind)
                .put("issued_at_ms", t.issuedAtMs)
                .put("expires_at_ms", t.expiresAtMs)
                .put("family_id", t.familyId)
                .put("revoked", t.revoked)
            t.replacedByHash?.let { o.put("replaced_by_hash", it) }
            tokenArr.put(o)
        }
        val codeArr = JSONArray()
        for (code in codes.values) {
            codeArr.put(
                JSONObject()
                    .put("code_hash", code.codeHash)
                    .put("client_id", code.clientId)
                    .put("redirect_uri", code.redirectUri)
                    .put("scope", code.scope)
                    .put("code_challenge", code.codeChallenge)
                    .put("issued_at_ms", code.issuedAtMs)
                    .put("expires_at_ms", code.expiresAtMs)
                    .put("used", code.used)
                    .apply { code.pairingSessionId?.let { put("pairing_session_id", it) } }
            )
        }
        val consumedArr = JSONArray()
        for (c in consumed.values) {
            consumedArr.put(JSONObject().put("code_hash", c.codeHash).put("family_id", c.familyId).put("expires_at_ms", c.expiresAtMs))
        }
        return root.put("clients", clientArr).put("tokens", tokenArr).put("codes", codeArr).put("consumed_codes", consumedArr).toString()
    }

    companion object {
        /** Token-endpoint client authentication methods this server issues and accepts. */
        val SUPPORTED_AUTH_METHODS = listOf("none", "client_secret_post", "client_secret_basic")
        const val CODE_TTL_MS = 5 * 60 * 1000L
        const val REFRESH_TTL_MS = 30L * 24 * 60 * 60 * 1000L
        /** A redeemed code stays recognisable as long as the refresh token of its family can live. */
        const val CONSUMED_CODE_TTL_MS = REFRESH_TTL_MS
        const val MAX_CONSUMED = 1024
        const val MAX_REVOKED_REFRESH = 256
        const val MAX_TOKENS = 512
        const val MAX_CODES = 256
        const val MAX_CLIENTS = 64
        const val UNACTIVATED_CLIENT_TTL_MS = 15 * 60 * 1000L
        const val MAX_SERIALIZED = 4_000_000
        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1", "[::1]")

        fun isValidCodeChallenge(challenge: String): Boolean {
            if (challenge.length !in 43..128) return false
            return challenge.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
        }

        fun isValidRedirectUri(uri: String): Boolean {
            if (uri.isBlank() || uri.length > 2048) return false
            if (uri.any { it.isWhitespace() || it.code < 0x20 }) return false
            if (uri.contains('*')) return false
            return try {
                val u = URI(uri)
                if (u.fragment != null || u.userInfo != null) return false
                val scheme = u.scheme ?: return false
                if (!scheme.matches(Regex("[a-zA-Z][a-zA-Z0-9+.-]*"))) return false
                val host = u.host ?: return false
                // java.net.URI accepts any digit run as a port (e.g. 99999) and reports -1 on overflow,
                // so validate the raw authority text: an explicit port must be 1..65535.
                val authority = u.rawAuthority ?: return false
                val portText: String? = if (authority.startsWith("[")) {
                    val rest = authority.substringAfter(']')
                    when {
                        rest.isEmpty() -> null
                        rest.startsWith(":") -> rest.substring(1)
                        else -> return false
                    }
                } else if (authority.contains(':')) {
                    authority.substringAfterLast(':')
                } else {
                    null
                }
                if (portText != null) {
                    if (!portText.matches(Regex("[0-9]{1,5}"))) return false
                    if (portText.toInt() !in 1..65535) return false
                }
                // Only https, or http bound to a loopback host (RFC 8252 native-app redirects).
                when (scheme.lowercase()) {
                    "https" -> host.isNotBlank()
                    "http" -> host.lowercase() in LOOPBACK_HOSTS
                    else -> false
                }
            } catch (e: Exception) {
                false
            }
        }

        fun deserialize(json: String?): OAuthStore {
            // Oversized/corrupt blobs fail closed (an empty store grants no access). The write
            // path prunes expired/revoked records so this guard is not expected to trigger.
            if (json.isNullOrBlank() || json.length > MAX_SERIALIZED) return OAuthStore()
            return try {
                val root = JSONObject(json)
                val clients = linkedMapOf<String, ClientRecord>()
                val clientArr = root.optJSONArray("clients") ?: JSONArray()
                for (i in 0 until clientArr.length()) {
                    val o = clientArr.optJSONObject(i) ?: continue
                    val id = o.optString("client_id")
                    if (id.isBlank()) continue
                    val uris = mutableListOf<String>()
                    val ua = o.optJSONArray("redirect_uris") ?: JSONArray()
                    for (j in 0 until ua.length()) uris.add(ua.optString(j))
                    val secretHash = o.optString("secret_hash", "").takeIf { it.isNotBlank() }
                    clients[id] = ClientRecord(
                        clientId = id,
                        name = o.optString("client_name", "MCP client").ifBlank { "MCP client" },
                        redirectUris = uris,
                        scope = o.optString("scope", Scope.READ),
                        secretHash = secretHash,
                        createdAtMs = o.optLong("created_at_ms", 0L),
                        activated = o.optBoolean("activated", true),
                        // Legacy records predate method persistence: derive from secret presence.
                        tokenEndpointAuthMethod = o.optString("token_endpoint_auth_method", "")
                            .takeIf { it in SUPPORTED_AUTH_METHODS }
                            ?: if (secretHash == null) "none" else "client_secret_post"
                    )
                }
                val tokens = linkedMapOf<String, TokenRecord>()
                val tokenArr = root.optJSONArray("tokens") ?: JSONArray()
                for (i in 0 until tokenArr.length()) {
                    val o = tokenArr.optJSONObject(i) ?: continue
                    val hash = o.optString("token_hash")
                    if (hash.isBlank()) continue
                    tokens[hash] = TokenRecord(
                        tokenHash = hash,
                        clientId = o.optString("client_id"),
                        scope = o.optString("scope", Scope.READ),
                        kind = o.optString("kind", "access"),
                        issuedAtMs = o.optLong("issued_at_ms", 0L),
                        expiresAtMs = o.optLong("expires_at_ms", 0L),
                        familyId = o.optString("family_id"),
                        revoked = o.optBoolean("revoked", false),
                        replacedByHash = o.optString("replaced_by_hash", "").takeIf { it.isNotBlank() }
                    )
                }
                val codes = linkedMapOf<String, CodeRecord>()
                val codeArr = root.optJSONArray("codes") ?: JSONArray()
                for (i in 0 until codeArr.length()) {
                    val o = codeArr.optJSONObject(i) ?: continue
                    val hash = o.optString("code_hash")
                    if (hash.isBlank()) continue
                    codes[hash] = CodeRecord(
                        codeHash = hash,
                        clientId = o.optString("client_id"),
                        redirectUri = o.optString("redirect_uri"),
                        scope = o.optString("scope", Scope.READ),
                        codeChallenge = o.optString("code_challenge"),
                        issuedAtMs = o.optLong("issued_at_ms", 0L),
                        expiresAtMs = o.optLong("expires_at_ms", 0L),
                        used = o.optBoolean("used", false),
                        pairingSessionId = o.optString("pairing_session_id", "").takeIf { it.isNotBlank() }
                    )
                }
                val consumed = linkedMapOf<String, ConsumedCode>()
                val consumedArr = root.optJSONArray("consumed_codes") ?: JSONArray()
                for (i in 0 until consumedArr.length()) {
                    val o = consumedArr.optJSONObject(i) ?: continue
                    val hash = o.optString("code_hash")
                    val family = o.optString("family_id")
                    if (hash.isBlank() || family.isBlank()) continue
                    consumed[hash] = ConsumedCode(hash, family, o.optLong("expires_at_ms", 0L))
                }
                OAuthStore(clients, tokens, codes, consumed)
            } catch (e: Exception) {
                OAuthStore()
            }
        }
    }
}
