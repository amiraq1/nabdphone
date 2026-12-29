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
    /** Luminous frame around the screen edges while a tool executes. Default on; can be switched off entirely. */
    const val KEY_ACTIVITY_GLOW = "activity_glow_on"
    /** Master switch for every phone:control tool. Off until the person turns it on. */
    const val KEY_CONTROL_ENABLED = "control_enabled"
    /** Whether phone:control is allowed while NetMode.FUNNEL is active. Default false (disabled in Funnel). */
    const val KEY_ALLOW_CONTROL_IN_FUNNEL = "allow_control_in_funnel"
    /** Per-session allowed packages for phone:control; empty by default (blocks control inside apps). */
    const val KEY_CONTROL_ALLOWLIST = "control_allowlist_packages"
    /** Free control mode: skip the control allowlist entirely. Off by default; sensitive apps and this app stay blocked. */
    const val KEY_FREE_CONTROL = "free_control_on"
    /** Separate allowlist for phone_reply_notification; empty by default (blocks all replies). */
    const val KEY_REPLY_ALLOWLIST = "reply_allowlist_packages"
    /** Ask for approval on every control action, not just the high-risk ones. Kept only for migration and for syncing the legacy key. */
    const val KEY_APPROVE_EACH = "approve_each_control"
    /** The approval strictness level: "safe_auto", "balanced" or "strict". */
    const val KEY_APPROVAL_STRICTNESS = "approval_strictness"
    const val KEY_PAIRING_WRAPPED = "pairing_wrapped"
    const val KEY_PAIRING_ISSUED_AT = "pairing_issued_at"
    const val KEY_PAIRING_WINDOW_UNTIL = "pairing_window_until"
    const val KEY_NET_MODE = "net_mode"
    const val KEY_TS_HOSTNAME = "ts_hostname"
    const val KEY_TS_AUTHKEY_WRAPPED = "ts_authkey_wrapped"
    const val KEY_PAIRING_CLAIM_CLIENT = "pairing_claim_client"
    /** Random UUID identifying the live pairing session; absent = no live session (incl. legacy state). */
    const val KEY_PAIRING_SESSION_ID = "pairing_session_id"
    /** Pre-UUID claim binding; read by nothing, removed on every session write so it cannot resurrect. */
    const val KEY_PAIRING_CLAIM_ISSUED_AT_LEGACY = "pairing_claim_issued_at"
    const val KEY_PAIRING_FAILURES = "pairing_failures"
    const val KEY_PAIRING_LOCKOUT_UNTIL = "pairing_lockout_until"
    /** UI-only: the first-run welcome slides are shown once, then never again. */
    const val KEY_ONBOARDING_DONE = "onboarding_done"
    /** Monotonic epoch bumped on revokeAll so the daemon invalidates all clients/tokens. */
    const val KEY_DAEMON_REVOKED_EPOCH = "daemon_revoked_epoch"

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
    fun allowControlInFunnel(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ALLOW_CONTROL_IN_FUNNEL, false)
    fun controlAllowlist(ctx: Context): Set<String> =
        PackageList.parse(prefs(ctx).getString(KEY_CONTROL_ALLOWLIST, "").orEmpty()).toSet()
    /** Pure: free control is only active while control itself is enabled. */
    fun isFreeControlActive(controlEnabled: Boolean, freeControlPref: Boolean): Boolean =
        controlEnabled && freeControlPref
    fun freeControlOn(ctx: Context): Boolean =
        isFreeControlActive(controlEnabled(ctx), prefs(ctx).getBoolean(KEY_FREE_CONTROL, false))
    fun setFreeControl(ctx: Context, enabled: Boolean) {
        val value = enabled && controlEnabled(ctx)
        prefs(ctx).edit().putBoolean(KEY_FREE_CONTROL, value).apply()
    }
    /** Pure: free mode passes null, which disables ControlPolicy's allowlist check. */
    fun effectiveControlAllowlist(freeControl: Boolean, allowlist: Set<String>): Set<String>? =
        if (freeControl) null else allowlist
    fun controlAllowlistOrNull(ctx: Context): Set<String>? =
        effectiveControlAllowlist(freeControlOn(ctx), controlAllowlist(ctx))
    fun replyAllowlist(ctx: Context): Set<String> =
        PackageList.parse(prefs(ctx).getString(KEY_REPLY_ALLOWLIST, "").orEmpty()).toSet()
    fun clearSessionAllowlists(ctx: Context) {
        prefs(ctx).edit().remove(KEY_CONTROL_ALLOWLIST).remove(KEY_REPLY_ALLOWLIST).commit()
    }
    fun clearFreeControl(ctx: Context) {
        prefs(ctx).edit().putBoolean(KEY_FREE_CONTROL, false).commit()
    }
    /** Approval strictness. Defaults to SAFE_AUTO: today's fresh-install behaviour (approveEachControl default false). */
    fun approvalStrictness(ctx: Context): ApprovalStrictness {
        val p = prefs(ctx)
        val stored = try {
            p.getString(KEY_APPROVAL_STRICTNESS, null)
        } catch (_: ClassCastException) {
            null // wrong type (e.g. stored as a boolean/int): fail closed in the derivation.
        }
        val storedPresent = try { p.contains(KEY_APPROVAL_STRICTNESS) } catch (_: ClassCastException) { false }
        val legacyPresent = try { p.contains(KEY_APPROVE_EACH) } catch (_: ClassCastException) { false }
        val legacyApproveEach = try { p.getBoolean(KEY_APPROVE_EACH, false) } catch (_: ClassCastException) { true }
        return deriveApprovalStrictness(stored, storedPresent, legacyPresent, legacyApproveEach)
    }

    /**
     * Writes the new key and keeps the legacy boolean in sync (STRICT -> true, otherwise false) so
     * downgrade compatibility and migration keep working. Not deprecated; only [approveEachControl]
     * is.
     */
    fun setApprovalStrictness(ctx: Context, level: ApprovalStrictness) {
        prefs(ctx).edit()
            .putString(KEY_APPROVAL_STRICTNESS, level.storageValue)
            .putBoolean(KEY_APPROVE_EACH, level == ApprovalStrictness.STRICT)
            .apply()
    }

    /**
     * Migration + derivation, pure and unit-tested. Order of precedence:
     *  - stored key present and valid        -> that level
     *  - stored key present but corrupt/unknown -> STRICT (fail closed, never looser)
     *  - stored absent, legacy present         -> legacy true = STRICT, false = SAFE_AUTO
     *  - both absent (fresh install)           -> SAFE_AUTO (today's approveEachControl default is false)
     *  - legacy present but wrong type         -> STRICT
     */
    fun deriveApprovalStrictness(
        stored: String?,
        storedPresent: Boolean,
        legacyPresent: Boolean,
        legacyApproveEach: Boolean
    ): ApprovalStrictness {
        if (storedPresent) return ApprovalStrictness.fromStorage(stored)
        if (legacyPresent) return if (legacyApproveEach) ApprovalStrictness.STRICT else ApprovalStrictness.SAFE_AUTO
        // Fresh install: this is exactly the old behaviour (approveEachControl defaults to false).
        return ApprovalStrictness.SAFE_AUTO
    }

    /** Legacy helper kept for migration/sync only; the bridge no longer reads it. */
    fun approveEachControl(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_APPROVE_EACH, false)
    fun controlIndicatorOn(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_CONTROL_INDICATOR, false)
    fun onboardingDone(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ONBOARDING_DONE, false)
    fun pulseOrbOn(ctx: Context): Boolean = controlEnabled(ctx) && prefs(ctx).getBoolean(KEY_PULSE_ORB, true)
    fun daemonRevokedEpoch(ctx: Context): Long = prefs(ctx).getLong(KEY_DAEMON_REVOKED_EPOCH, 0L)
    @android.annotation.SuppressLint("ApplySharedPref")
    fun bumpDaemonRevokedEpoch(ctx: Context): Long {
        val next = daemonRevokedEpoch(ctx) + 1L
        prefs(ctx).edit().putLong(KEY_DAEMON_REVOKED_EPOCH, next).commit()
        return next
    }
    fun activityGlowOn(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ACTIVITY_GLOW, true)
}
