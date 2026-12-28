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
    private val onLockdownFailure: (String) -> Unit = { type ->
        try {
            android.util.Log.e("CachedOAuthStore", type)
        } catch (_: RuntimeException) {
        }
    },
    private val clock: () -> Long = { System.currentTimeMillis() }
) : OAuthPort {
    private val lock = Any()
    private var cache: OAuthStore? = null
    private var lastBlob: String? = null

    @Volatile
    private var storageLockdown = storage.isLockedDown()
    private var pendingLockdownPersist = false

    fun isLockedDown(): Boolean = synchronized(lock) { storageLockdown }

    private fun checkLockdownLocked(): Boolean {
        if (storageLockdown && pendingLockdownPersist) {
            if (storage.setLockdown(true)) {
                pendingLockdownPersist = false
            } else {
                onLockdownFailure("lockdown_marker_retry_failed")
            }
        }
        return storageLockdown
    }

    private fun enterLockdown(): Boolean {
        storageLockdown = true
        if (storage.setLockdown(true)) {
            pendingLockdownPersist = false
            return true
        }
        onLockdownFailure("lockdown_marker_write_failed")
        // Last resort: wipe the stored OAuth blob so a restart cannot load un-revoked state.
        if (storage.clear()) {
            lastBlob = null
            pendingLockdownPersist = false
            return true
        }
        onLockdownFailure("lockdown_blob_clear_failed")
        pendingLockdownPersist = true
        return false
    }

    private fun store(): OAuthStore {
        cache?.let { return it }
        val raw = storage.read()
        val loaded = OAuthStore.deserialize(raw)
        cache = loaded
        lastBlob = raw
        return loaded
    }

    private fun persist(s: OAuthStore, keepCacheOnFail: Boolean = false): Boolean {
        s.pruneForStorage(clock())
        val json = s.serialize()
        if (json == lastBlob) return true
        if (json.length > OAuthStore.MAX_SERIALIZED || !storage.write(json)) {
            if (keepCacheOnFail) {
                // Fail closed on security mutations: persist durable lockdown marker and never reload stale disk state.
                return enterLockdown()
            } else {
                cache = null
                lastBlob = null
                return false
            }
        }
        lastBlob = json
        return true
    }

    private fun <T> mutate(keepCacheOnFail: Boolean = false, f: (OAuthStore) -> T): T {
        val s = store()
        val result = f(s)
        persist(s, keepCacheOnFail)
        return result
    }

    override fun registerClient(
        name: String?, redirectUris: List<String>, scope: String?, nowMs: Long,
        tokenEndpointAuthMethod: String?
    ): RegisterOutcome =
        synchronized(lock) {
            if (checkLockdownLocked()) return@synchronized RegisterOutcome.Failure("temporarily_unavailable", "storage lockdown")
            mutate { it.registerClient(name, redirectUris, scope, nowMs, tokenEndpointAuthMethod) }
        }

    override fun createAuthorizationCode(
        clientId: String, redirectUri: String, scope: String, codeChallenge: String, nowMs: Long,
        pairingSessionId: String?
    ): CreateCodeOutcome = synchronized(lock) {
        if (checkLockdownLocked()) return@synchronized CreateCodeOutcome.Failure("temporarily_unavailable", "storage lockdown")
        mutate { it.createAuthorizationCode(clientId, redirectUri, scope, codeChallenge, nowMs, pairingSessionId) }
    }

    override fun exchangeAuthorizationCode(
        code: String, clientId: String?, redirectUri: String?, codeVerifier: String?,
        clientSecret: String?, nowMs: Long, clientAuthMethod: String?
    ): TokenOutcome = synchronized(lock) {
        if (checkLockdownLocked()) return@synchronized TokenOutcome.Failure("temporarily_unavailable", "storage lockdown")
        mutate(keepCacheOnFail = true) {
            it.exchangeAuthorizationCode(code, clientId, redirectUri, codeVerifier, clientSecret, nowMs, clientAuthMethod)
        }
    }

    override fun rotateRefreshToken(
        refreshToken: String, clientId: String?, clientSecret: String?, nowMs: Long,
        clientAuthMethod: String?
    ): TokenOutcome = synchronized(lock) {
        if (checkLockdownLocked()) return@synchronized TokenOutcome.Failure("temporarily_unavailable", "storage lockdown")
        mutate(keepCacheOnFail = true) {
            it.rotateRefreshToken(refreshToken, clientId, clientSecret, nowMs, clientAuthMethod)
        }
    }

    override fun validateAccessToken(token: String, nowMs: Long): AccessOutcome =
        synchronized(lock) {
            if (checkLockdownLocked()) return AccessOutcome.Invalid("storage_lockdown")
            store().validateAccessToken(token, nowMs)
        }

    override fun revokeToken(
        token: String, clientId: String?, clientSecret: String?, clientAuthMethod: String?
    ): Boolean =
        synchronized(lock) {
            if (checkLockdownLocked()) return@synchronized false
            val s = store()
            val revoked = s.revokeToken(token, clientId, clientSecret, clientAuthMethod)
            val durable = persist(s, keepCacheOnFail = revoked)
            revoked && durable
        }

    override fun invalidatePendingAuthorizationCodes() {
        synchronized(lock) {
            if (checkLockdownLocked()) return
            mutate(keepCacheOnFail = true) { it.invalidatePendingAuthorizationCodes() }
        }
    }

    override fun authorizationCodePairingSession(code: String): String? = synchronized(lock) {
        if (checkLockdownLocked()) null else store().authorizationCodePairingSession(code)
    }

    override fun invalidateAuthorizationCode(code: String) {
        synchronized(lock) {
            if (checkLockdownLocked()) return
            mutate(keepCacheOnFail = true) { it.invalidateAuthorizationCode(code) }
        }
    }

    override fun revokeAll() {
        synchronized(lock) {
            val s = store()
            s.revokeAll()
            if (storage.clear() && (!storageLockdown || storage.setLockdown(false))) {
                lastBlob = null
                storageLockdown = false
                pendingLockdownPersist = false
            } else {
                enterLockdown()
            }
        }
    }

    override fun listClients(): List<ClientRecord> = synchronized(lock) {
        if (checkLockdownLocked()) emptyList() else store().listClients()
    }

    override fun clientCount(): Int = synchronized(lock) {
        if (checkLockdownLocked()) 0 else store().clientCount()
    }
}
