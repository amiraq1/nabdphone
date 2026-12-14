package com.amnabd.nabdphone

import android.annotation.SuppressLint
import android.content.Context

/**
 * SharedPreferences-backed OAuthPort. The serialized store contains only SHA-256 hashes of
 * client secrets, authorization codes and tokens (see OAuthStore); plaintext secrets never touch
 * disk. All instances share one process-wide [CachedOAuthStore], so server threads and the UI see
 * the same state and the JSON is not re-parsed per request.
 */
class PersistentOAuthStore(ctx: Context) : OAuthPort by shared(ctx.applicationContext) {

    private class PrefsBlobStorage(private val ctx: Context) : BlobStorage {
        override fun read(): String? = Prefs.prefs(ctx).getString(KEY, null)

        // commit(): synchronous and atomic at the file level (temp file + rename inside the framework).
        @SuppressLint("ApplySharedPref")
        override fun write(blob: String): Boolean = Prefs.prefs(ctx).edit().putString(KEY, blob).commit()

        @SuppressLint("ApplySharedPref")
        override fun clear(): Boolean = Prefs.prefs(ctx).edit().remove(KEY).commit()
    }

    companion object {
        private const val KEY = "oauth_store_v1"

        @Volatile
        private var instance: CachedOAuthStore? = null

        private fun shared(ctx: Context): CachedOAuthStore =
            instance ?: synchronized(this) {
                instance ?: CachedOAuthStore(PrefsBlobStorage(ctx)).also { instance = it }
            }
    }
}
