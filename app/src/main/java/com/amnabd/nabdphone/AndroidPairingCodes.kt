package com.amnabd.nabdphone

import android.annotation.SuppressLint
import android.content.Context

/**
 * Process-wide [PairingCodes] for the app: the activity and the bridge service both call
 * [get], so they share one instance, one SharedPreferences key and one Keystore alias.
 */
object AndroidPairingCodes {
    @Volatile
    private var instance: PairingCodes? = null

    fun get(ctx: Context): PairingCodes =
        instance ?: synchronized(this) {
            instance ?: build(ctx.applicationContext).also { instance = it }
        }

    private fun build(ctx: Context): PairingCodes = PairingCodes(
        box = object : SecretBox {
            override fun seal(plain: String): String = PairingStore.wrap(ctx, plain)
            override fun open(sealed: String): String? = PairingStore.unwrap(ctx, sealed)
        },
        store = object : ValueStore {
            override fun read(): String? = Prefs.prefs(ctx).getString(Prefs.KEY_PAIRING_WRAPPED, null)

            // commit(): the service thread must never see the old code after the UI showed the new one.
            @SuppressLint("ApplySharedPref")
            override fun write(value: String): Boolean =
                Prefs.prefs(ctx).edit().putString(Prefs.KEY_PAIRING_WRAPPED, value).commit()

            @SuppressLint("ApplySharedPref")
            override fun clear(): Boolean = Prefs.prefs(ctx).edit().remove(Prefs.KEY_PAIRING_WRAPPED).commit()
        }
    )
}
