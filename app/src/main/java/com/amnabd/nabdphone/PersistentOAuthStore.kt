package com.amnabd.nabdphone

import android.content.Context

/**
 * SharedPreferences-backed OAuthPort. The serialized store contains only SHA-256
 * hashes of client secrets, authorization codes and tokens (see OAuthStore);
 * plaintext secrets never touch disk. Every operation is load -> act -> save
 * under one process-wide lock so server threads and the UI agree.
 */
class PersistentOAuthStore(ctx: Context) : OAuthPort {
    private val appCtx: Context = ctx.applicationContext

    companion object {
        private const val KEY = "oauth_store_v1"
        private val LOCK = Any()
    }

    private fun load(): OAuthStore =
        OAuthStore.deserialize(Prefs.prefs(appCtx).getString(KEY, null))

    private fun save(store: OAuthStore) {
        // Prune expired/revoked records before writing. Never overwrite a good store with an
        // oversized blob: the next load would fail closed and drop every pairing.
        store.pruneForStorage(System.currentTimeMillis())
        val json = store.serialize()
        if (json.length <= OAuthStore.MAX_SERIALIZED) {
            Prefs.prefs(appCtx).edit().putString(KEY, json).apply()
        }
    }

    override fun registerClient(name: String?, redirectUris: List<String>, scope: String?, nowMs: Long): RegisterOutcome =
        synchronized(LOCK) {
            val store = load()
            val result = store.registerClient(name, redirectUris, scope, nowMs)
            save(store)
            result
        }

    override fun createAuthorizationCode(
        clientId: String, redirectUri: String, scope: String, codeChallenge: String, nowMs: Long
    ): CreateCodeOutcome = synchronized(LOCK) {
        val store = load()
        val result = store.createAuthorizationCode(clientId, redirectUri, scope, codeChallenge, nowMs)
        save(store)
        result
    }

    override fun exchangeAuthorizationCode(
        code: String, clientId: String?, redirectUri: String?, codeVerifier: String?,
        clientSecret: String?, nowMs: Long
    ): TokenOutcome = synchronized(LOCK) {
        val store = load()
        val result = store.exchangeAuthorizationCode(code, clientId, redirectUri, codeVerifier, clientSecret, nowMs)
        save(store)
        result
    }

    override fun rotateRefreshToken(
        refreshToken: String, clientId: String?, clientSecret: String?, nowMs: Long
    ): TokenOutcome = synchronized(LOCK) {
        val store = load()
        val result = store.rotateRefreshToken(refreshToken, clientId, clientSecret, nowMs)
        save(store)
        result
    }

    override fun validateAccessToken(token: String, nowMs: Long): AccessOutcome =
        synchronized(LOCK) { load().validateAccessToken(token, nowMs) }

    override fun revokeToken(token: String, clientId: String?, clientSecret: String?): Boolean =
        synchronized(LOCK) {
            val store = load()
            val result = store.revokeToken(token, clientId, clientSecret)
            save(store)
            result
        }

    override fun revokeAll() = synchronized(LOCK) {
        val store = load()
        store.revokeAll()
        save(store)
    }

    override fun listClients(): List<ClientRecord> = synchronized(LOCK) { load().listClients() }

    override fun clientCount(): Int = synchronized(LOCK) { load().clientCount() }
}
