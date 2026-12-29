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

    fun stateFile(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    fun clear(ctx: Context) {
        try {
            stateFile(ctx).delete()
        } catch (_: Exception) {
        }
    }

    fun readClients(ctx: Context): List<ClientRecord> = readClientsFromFile(stateFile(ctx))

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
