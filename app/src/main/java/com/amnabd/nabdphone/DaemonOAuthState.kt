package com.amnabd.nabdphone

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Reads/clears the daemon's persisted OAuth client list (`filesDir/daemon-oauth.json`).
 * The file holds only SHA-256 hashes and client metadata; resetting `tsnet-state` never touches it.
 */
object DaemonOAuthState {
    private const val FILE_NAME = "daemon-oauth.json"
    private val cache = DaemonClientCache()

    fun stateFile(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    fun clear(ctx: Context) {
        cache.invalidate()
        try {
            stateFile(ctx).delete()
        } catch (_: Exception) {
        }
    }

    fun invalidateCache() {
        cache.invalidate()
    }

    fun readClients(ctx: Context): List<ClientRecord> = cache.getClients(stateFile(ctx))

    fun readClientCount(ctx: Context): Int = cache.getClientCount(stateFile(ctx))

    internal fun readClientsFromFile(file: File): List<ClientRecord> {
        if (!file.isFile) return emptyList()
        return try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val clientsObj = root.optJSONObject("clients") ?: return emptyList()
            val out = mutableListOf<ClientRecord>()
            for (key in clientsObj.keys()) {
                val c = clientsObj.optJSONObject(key) ?: continue
                val urisArr = c.optJSONArray("redirect_uris")
                val uris = mutableListOf<String>()
                if (urisArr != null) {
                    for (i in 0 until urisArr.length()) {
                        urisArr.optString(i).takeIf { it.isNotBlank() }?.let { uris.add(it) }
                    }
                }
                out.add(
                    ClientRecord(
                        clientId = c.optString("client_id", key),
                        name = c.optString("name", "MCP client"),
                        redirectUris = uris,
                        scope = c.optString("scope", Scope.READ),
                        secretHash = c.optString("secret_hash", "").ifBlank { null },
                        createdAtMs = c.optLong("created_at_ms", 0L),
                        activated = c.optBoolean("activated", false),
                        tokenEndpointAuthMethod = c.optString("token_endpoint_auth_method", "none")
                    )
                )
            }
            out.sortedBy { it.createdAtMs }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

/**
 * Thread-safe, fail-closed cache for `daemon-oauth.json` clients and count.
 *
 * Invalidation triggers:
 * 1. Explicit [invalidate] calls on revoke (`revokeAll`, `revokeToken`), pairing claim/completion,
 *    or state clear.
 * 2. File metadata mismatch: any change to `file.isFile`, `file.lastModified()`, or `file.length()`
 *    re-parses the file before returning.
 * 3. Missing or unreadable file: fails closed by clearing the cache and returning empty / `0`.
 */
class DaemonClientCache(
    private val reader: (File) -> List<ClientRecord> = DaemonOAuthState::readClientsFromFile
) {
    private data class Snapshot(val mtime: Long, val length: Long, val clients: List<ClientRecord>)

    private val lock = Any()
    @Volatile
    private var cached: Snapshot? = null

    fun invalidate() {
        synchronized(lock) {
            cached = null
        }
    }

    fun getClients(file: File): List<ClientRecord> {
        if (!file.isFile) {
            synchronized(lock) { cached = null }
            return emptyList()
        }
        val mtime = file.lastModified()
        val len = file.length()
        val cur = cached
        if (cur != null && cur.mtime == mtime && cur.length == len && mtime > 0L) {
            return cur.clients
        }
        synchronized(lock) {
            if (!file.isFile) {
                cached = null
                return emptyList()
            }
            val m2 = file.lastModified()
            val l2 = file.length()
            val c2 = cached
            if (c2 != null && c2.mtime == m2 && c2.length == l2 && m2 > 0L) {
                return c2.clients
            }
            val parsed = reader(file)
            cached = Snapshot(m2, l2, parsed)
            return parsed
        }
    }

    fun getClientCount(file: File): Int = getClients(file).size
}
