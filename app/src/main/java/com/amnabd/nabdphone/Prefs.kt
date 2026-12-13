package com.amnabd.nabdphone

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    const val NAME = "nabdphone"
    const val KEY_GUARD = "sensitive_guard_on"
    const val KEY_PAUSE = "pause_on"
    const val KEY_EXTRA_SENSITIVE = "extra_sensitive_packages"

    fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun guardOn(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_GUARD, true)
    fun pauseOn(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_PAUSE, false)

    fun extraSensitive(ctx: Context): List<String> {
        val raw = prefs(ctx).getString(KEY_EXTRA_SENSITIVE, "") ?: ""
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }
}