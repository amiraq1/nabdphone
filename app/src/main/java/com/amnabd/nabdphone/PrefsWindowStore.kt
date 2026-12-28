package com.amnabd.nabdphone

import android.annotation.SuppressLint
import android.content.Context

/** Pairing-window deadline kept in SharedPreferences; writes are synchronous so a close cannot be lost. */
class PrefsWindowStore(ctx: Context) : WindowStore {
    private val appCtx: Context = ctx.applicationContext

    override fun until(): Long = Prefs.prefs(appCtx).getLong(Prefs.KEY_PAIRING_WINDOW_UNTIL, 0L)

    @SuppressLint("ApplySharedPref")
    override fun setUntil(valueMs: Long): Boolean =
        Prefs.prefs(appCtx).edit().putLong(Prefs.KEY_PAIRING_WINDOW_UNTIL, valueMs).commit()
}
