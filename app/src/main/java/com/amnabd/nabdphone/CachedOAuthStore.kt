package com.amnabd.nabdphone

/** Where the serialized store lives. [write] must be durable and return false on failure. */
interface BlobStorage {
    fun read(): String?
    fun write(blob: String): Boolean
    fun clear(): Boolean = write("")
    fun isLockedDown(): Boolean = false
    fun setLockdown(locked: Boolean): Boolean = true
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

    @Volatile
    private var storageLockdown = storage.isLockedDown()

    fun isLockedDown(): Boolean = synchronized(lock) { storageLockdown }

    private fun enterLockdown() {
        storageLockdown = true
        if (!storage.setLockdown(true)) {
            // Last resort: wipe the stored OAuth blob so a restart cannot load un-revoked state.
            storage.clear()
        }
    }

    private fun store(): OAuthStore {
        cache?.let { return it }
        val raw = storage.read()
        val loaded = OAuthStore.deserialize(raw)
        cache = loaded
        lastBlob = raw
        return loaded
    }

    private fun persist(s: OAuthStore, keepCacheOnFail: Boolean = false) {
        s.pruneForStorage(clock())
        val json = s.serialize()
        if (json == lastBlob) return
        if (json.length > OAuthStore.MAX_SERIALIZED || !storage.write(json)) {
            if (keepCacheOnFail) {
                // Fail closed on revocation: persist durable lockdown marker and never reload un-revoked state.
                enterLockdown()
            } else {
                cache = null
                lastBlob = null
            }
            return
        }
        lastBlob = json
    }

    private fun <T> mutate(keepCacheOnFail: (T) -> Boolean = { false }, f: (OAuthStore) -> T): T = synchronized(lock) {
        val s = store()
        val result = f(s)
        persist(s, keepCacheOnFail(result))
        result
    }

    override fun registerClient(name: String?, redirectUris: List<String>, scope: String?, nowMs: Long): RegisterOutcome {
        if (isLockedDown()) return RegisterOutcome.Failure("temporarily_unavailable", "storage lockdown")
        return mutate { it.registerClient(name, redirectUris, scope, nowMs) }
    }

    override fun createAuthorizationCode(
        clientId: String, redirectUri: String, scope: String, codeChallenge: String, nowMs: Long
    ): CreateCodeOutcome {
        if (isLockedDown()) return CreateCodeOutcome.Failure("temporarily_unavailable", "storage lockdown")
        return mutate { it.createAuthorizationCode(clientId, redirectUri, scope, codeChallenge, nowMs) }
    }

    override fun exchangeAuthorizationCode(
        code: String, clientId: String?, redirectUri: String?, codeVerifier: String?,
        clientSecret: String?, nowMs: Long
    ): TokenOutcome {
        if (isLockedDown()) return TokenOutcome.Failure("temporarily_unavailable", "storage lockdown")
        return mutate(keepCacheOnFail = { it is TokenOutcome.Failure && it.error == "invalid_grant" }) {
            it.exchangeAuthorizationCode(code, clientId, redirectUri, codeVerifier, clientSecret, nowMs)
        }
    }

    override fun rotateRefreshToken(
        refreshToken: String, clientId: String?, clientSecret: String?, nowMs: Long
    ): TokenOutcome {
        if (isLockedDown()) return TokenOutcome.Failure("temporarily_unavailable", "storage lockdown")
        return mutate(keepCacheOnFail = { it is TokenOutcome.Failure && it.error == "invalid_grant" }) {
            it.rotateRefreshToken(refreshToken, clientId, clientSecret, nowMs)
        }
    }

    override fun validateAccessToken(token: String, nowMs: Long): AccessOutcome =
        synchronized(lock) {
            if (storageLockdown) return AccessOutcome.Invalid("storage_lockdown")
            store().validateAccessToken(token, nowMs)
        }

    override fun revokeToken(token: String, clientId: String?, clientSecret: String?): Boolean =
        mutate(keepCacheOnFail = { it }) { it.revokeToken(token, clientId, clientSecret) }

    override fun revokeAll() = synchronized(lock) {
        val s = store()
        s.revokeAll()
        if (storage.clear() && (!storageLockdown || storage.setLockdown(false))) {
            lastBlob = null
            storageLockdown = false
        } else {
            enterLockdown()
        }
    }

    override fun listClients(): List<ClientRecord> = synchronized(lock) {
        if (storageLockdown) emptyList() else store().listClients()
    }

    override fun clientCount(): Int = synchronized(lock) {
        if (storageLockdown) 0 else store().clientCount()
    }
}
