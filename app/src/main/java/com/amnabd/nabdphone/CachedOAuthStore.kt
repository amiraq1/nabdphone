package com.amnabd.nabdphone

/** Where the serialized store lives. [write] must be durable and return false on failure. */
interface BlobStorage {
    fun read(): String?
    fun write(blob: String): Boolean
}

/**
 * Process-wide OAuth store with an in-memory cache. The JSON blob is parsed once, every
 * operation runs under one lock, and each mutation is written synchronously (SharedPreferences
 * commit() writes through a temp file + rename, so a crash leaves the old or the new file, never
 * a torn one). Reads (token validation) touch memory only.
 *
 * Failure policy (fail closed): if a write fails or the blob would exceed [OAuthStore.MAX_SERIALIZED],
 * the cache is dropped, so the next operation reloads what is really on disk. A rotation or an
 * issued token that could not be persisted therefore simply stops working.
 */
class CachedOAuthStore(
    private val storage: BlobStorage,
    private val clock: () -> Long = { System.currentTimeMillis() }
) : OAuthPort {
    private val lock = Any()
    private var cache: OAuthStore? = null
    private var lastBlob: String? = null

    private fun store(): OAuthStore {
        cache?.let { return it }
        val raw = storage.read()
        val loaded = OAuthStore.deserialize(raw)
        cache = loaded
        lastBlob = raw
        return loaded
    }

    private fun persist(s: OAuthStore) {
        s.pruneForStorage(clock())
        val json = s.serialize()
        if (json == lastBlob) return
        if (json.length > OAuthStore.MAX_SERIALIZED || !storage.write(json)) {
            cache = null
            lastBlob = null
            return
        }
        lastBlob = json
    }

    private fun <T> mutate(f: (OAuthStore) -> T): T = synchronized(lock) {
        val s = store()
        val result = f(s)
        persist(s)
        result
    }

    override fun registerClient(name: String?, redirectUris: List<String>, scope: String?, nowMs: Long): RegisterOutcome =
        mutate { it.registerClient(name, redirectUris, scope, nowMs) }

    override fun createAuthorizationCode(
        clientId: String, redirectUri: String, scope: String, codeChallenge: String, nowMs: Long
    ): CreateCodeOutcome = mutate { it.createAuthorizationCode(clientId, redirectUri, scope, codeChallenge, nowMs) }

    override fun exchangeAuthorizationCode(
        code: String, clientId: String?, redirectUri: String?, codeVerifier: String?,
        clientSecret: String?, nowMs: Long
    ): TokenOutcome = mutate { it.exchangeAuthorizationCode(code, clientId, redirectUri, codeVerifier, clientSecret, nowMs) }

    override fun rotateRefreshToken(
        refreshToken: String, clientId: String?, clientSecret: String?, nowMs: Long
    ): TokenOutcome = mutate { it.rotateRefreshToken(refreshToken, clientId, clientSecret, nowMs) }

    override fun validateAccessToken(token: String, nowMs: Long): AccessOutcome =
        synchronized(lock) { store().validateAccessToken(token, nowMs) }

    override fun revokeToken(token: String, clientId: String?, clientSecret: String?): Boolean =
        mutate { it.revokeToken(token, clientId, clientSecret) }

    override fun revokeAll() = mutate { it.revokeAll() }

    override fun listClients(): List<ClientRecord> = synchronized(lock) { store().listClients() }

    override fun clientCount(): Int = synchronized(lock) { store().clientCount() }
}
