package com.amnabd.nabdphone

import android.annotation.SuppressLint
import android.content.Context

/**
 * Optional Tailscale auth key, wrapped by the Android Keystore (same AES-GCM scheme as the pairing
 * code). The plaintext is never stored in SharedPreferences and never logged. Without a key the
 * helper falls back to interactive login through an auth URL.
 */
object TunnelSecretStore {
    fun read(ctx: Context): String? {
        val wrapped = Prefs.prefs(ctx).getString(Prefs.KEY_TS_AUTHKEY_WRAPPED, null) ?: return null
        return PairingStore.unwrap(ctx, wrapped)
    }

    @SuppressLint("ApplySharedPref")
    fun save(ctx: Context, authKey: String?) {
        val edit = Prefs.prefs(ctx).edit()
        val key = authKey?.trim().orEmpty()
        if (key.isEmpty()) edit.remove(Prefs.KEY_TS_AUTHKEY_WRAPPED)
        else edit.putString(Prefs.KEY_TS_AUTHKEY_WRAPPED, PairingStore.wrap(ctx, key))
        edit.commit()
    }

    fun isSet(ctx: Context): Boolean = Prefs.prefs(ctx).getString(Prefs.KEY_TS_AUTHKEY_WRAPPED, null) != null
}
