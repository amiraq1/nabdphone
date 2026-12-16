package com.amnabd.nabdphone

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    const val NAME = "nabdphone"
    const val KEY_GUARD = "sensitive_guard_on"
    const val KEY_PAUSE = "pause_on"
    const val KEY_EXTRA_SENSITIVE = "extra_sensitive_packages"
    const val KEY_START_ON_BOOT = "start_on_boot"
    const val KEY_CONTROL_INDICATOR = "control_indicator_on"
    const val KEY_PULSE_ORB = "pulse_orb_on"
    /** Master switch for every phone:control tool. Off until the person turns it on. */
    const val KEY_CONTROL_ENABLED = "control_enabled"
    /** Ask for approval on every control action, not just the high-risk ones. */
    const val KEY_APPROVE_EACH = "approve_each_control"
    const val KEY_PAIRING_WRAPPED = "pairing_wrapped"
    const val KEY_PAIRING_ISSUED_AT = "pairing_issued_at"
    const val KEY_PAIRING_WINDOW_UNTIL = "pairing_window_until"
    const val KEY_NET_MODE = "net_mode"
    const val KEY_TS_HOSTNAME = "ts_hostname"
    const val KEY_TS_AUTHKEY_WRAPPED = "ts_authkey_wrapped"
    const val KEY_PAIRING_FAILURES = "pairing_failures"
    const val KEY_PAIRING_LOCKOUT_UNTIL = "pairing_lockout_until"
    /** UI-only: the first-run welcome slides are shown once, then never again. */
    const val KEY_ONBOARDING_DONE = "onboarding_done"
    /** Opt-in background display («الشاشة الخلفية») consent toggle. Default OFF, independent of phone:control. */
    const val KEY_BG_DISPLAY_ENABLED = "bg_display_enabled"
    /** Whether this device has completed Wireless debugging pairing with the Keystore cert. */
    const val KEY_BG_DISPLAY_PAIRED = "bg_display_paired"
    /** Configurable idle timeout in minutes for background display sessions (enforced from Phase 2). */
    const val KEY_BG_DISPLAY_IDLE_TIMEOUT_MIN = "bg_display_idle_timeout_min"
    const val DEFAULT_BG_DISPLAY_IDLE_TIMEOUT_MIN = 10

    /** Preference keys that change what the read policy allows. Only these invalidate an in-flight read. */
    val POLICY_KEYS: Set<String> = setOf(KEY_GUARD, KEY_PAUSE, KEY_EXTRA_SENSITIVE)

    /** `key == null` means the preferences were cleared, which also changes the policy. */
    fun isPolicyKey(key: String?): Boolean = key == null || key in POLICY_KEYS

    fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    fun guardOn(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_GUARD, ReadPolicy.DEFAULT_GUARD)
    fun pauseOn(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_PAUSE, ReadPolicy.DEFAULT_PAUSE)
    fun extraSensitive(ctx: Context): List<String> =
        PackageList.parse(prefs(ctx).getString(KEY_EXTRA_SENSITIVE, "").orEmpty())
    fun netMode(ctx: Context): NetMode = NetMode.parse(prefs(ctx).getString(KEY_NET_MODE, null))
    fun tsHostname(ctx: Context): String = prefs(ctx).getString(KEY_TS_HOSTNAME, null)?.takeIf { NetMode.isValidHostname(it) } ?: "nabdphone"
    fun startOnBoot(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_START_ON_BOOT, false)
    fun controlEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_CONTROL_ENABLED, false)
    fun approveEachControl(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_APPROVE_EACH, false)
    fun controlIndicatorOn(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_CONTROL_INDICATOR, false)
    fun onboardingDone(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ONBOARDING_DONE, false)
    fun pulseOrbOn(ctx: Context): Boolean = controlEnabled(ctx) && prefs(ctx).getBoolean(KEY_PULSE_ORB, true)
    fun bgDisplayEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_BG_DISPLAY_ENABLED, false)
    fun bgDisplayPaired(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_BG_DISPLAY_PAIRED, false)
    fun bgDisplayIdleTimeoutMin(ctx: Context): Int =
        prefs(ctx).getInt(KEY_BG_DISPLAY_IDLE_TIMEOUT_MIN, DEFAULT_BG_DISPLAY_IDLE_TIMEOUT_MIN)
            .coerceIn(1, 60)
}
