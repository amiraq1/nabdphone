package com.amnabd.nabdphone

import android.annotation.SuppressLint
import android.content.Context

/**
 * Optional Tailscale auth key, wrapped by the Android Keystore (same AES-GCM scheme as the pairing
 * code). The plaintext is never stored in SharedPreferences and never logged. Without a key the
 * helper falls back to interactive login through an auth URL.
 */
object TunnelSecretStore {
    /** Distinguishes "no key" from "a key is stored but the Keystore could not decrypt it". */
    data class KeyState(val key: String?, val unreadable: Boolean)

    fun inspect(ctx: Context): KeyState {
        val wrapped = Prefs.prefs(ctx).getString(Prefs.KEY_TS_AUTHKEY_WRAPPED, null)
            ?: return KeyState(null, false)
        val plain = PairingStore.unwrap(ctx, wrapped)?.trim()
        return if (plain.isNullOrEmpty()) KeyState(null, true) else KeyState(plain, false)
    }

    fun read(ctx: Context): String? = inspect(ctx).key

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
