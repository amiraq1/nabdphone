package com.amnabd.nabdphone

import android.content.Context

enum class OneTaskAllowScope { READ_ONLY, READ_AND_CONTROL }

data class OneTaskAllowGrant(
    val packageName: String,
    val scope: OneTaskAllowScope,
    val durationMs: Long,
    val grantedAtMs: Long,
    val expiresAtMs: Long
)

data class OneTaskAllowEvent(
    val eventName: String,
    val packageName: String,
    val durationMs: Long,
    val scope: OneTaskAllowScope
)

sealed interface AllowGrantResult {
    data class Granted(val grant: OneTaskAllowGrant) : AllowGrantResult
    data class Refused(val reason: String) : AllowGrantResult
}

/**
 * Temporary one-task allow for a protected app. State lives in memory ONLY: nothing is written to
 * SharedPreferences or any file, so a process restart always starts with no allow.
 *
 * - The self app and critical security/settings packages can never be allowed.
 * - Only the on-device UI calls [grant]; no MCP argument or endpoint reaches it.
 * - Only one package is active at a time; a new grant replaces the old one.
 * - Time comes from [clock] so JVM tests control expiry without sleeping.
 */
class OneTaskAllowManager(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onEvent: (OneTaskAllowEvent) -> Unit = {}
) {
    companion object {
        const val MAX_TTL_MS = 5 * 60_000L
        const val DEFAULT_DURATION_MINUTES = 3
        val ALLOWED_MINUTES = listOf(2, 3, 5)
        /** Leaves of up to this long (for example a dialog or transition) do not cancel the allow. */
        const val AWAY_GRACE_MS = 15_000L
        const val SELF_PACKAGE = "com.amnabd.nabdphone"
        const val SETTINGS_PACKAGE = "com.android.settings"
        const val SYSTEM_UI_PACKAGE = "com.android.systemui"

        const val EVENT_GRANTED = "one_task_allow_granted"
        const val EVENT_EXPIRED = "one_task_allow_expired"
        const val EVENT_REVOKED = "one_task_allow_revoked"

        /** Packages that can never receive a temporary allow, regardless of user action. */
        val HARD_BLOCKED: Set<String> = setOf(SELF_PACKAGE, SETTINGS_PACKAGE, SYSTEM_UI_PACKAGE)

        private val pkgPattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

        fun isHardBlocked(pkg: String?): Boolean {
            if (pkg.isNullOrBlank()) return true
            if (ReadPolicy.isSelf(pkg)) return true
            if (pkg == SETTINGS_PACKAGE || pkg.startsWith("$SETTINGS_PACKAGE.")) return true
            if (pkg == SYSTEM_UI_PACKAGE || pkg.startsWith("$SYSTEM_UI_PACKAGE.")) return true
            return pkg in HARD_BLOCKED
        }
    }

    private class State(
        val grant: OneTaskAllowGrant,
        var awaySinceMs: Long? = null
    )

    private val lock = Any()
    private var state: State? = null

    private fun emit(event: OneTaskAllowEvent) {
        try { onEvent(event) } catch (_: Exception) { /* logging must never break policy */ }
    }

    /**
     * Grants a temporary allow. [durationMinutes] is limited to 2, 3 or 5 minutes; larger values are
     * clamped to 5 minutes. Any previous grant is revoked first so only one package is ever active.
     */
    fun grant(
        packageName: String?,
        durationMinutes: Int = DEFAULT_DURATION_MINUTES,
        scope: OneTaskAllowScope = OneTaskAllowScope.READ_ONLY
    ): AllowGrantResult {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg.length > 255 || !pkgPattern.matches(pkg)) {
            return AllowGrantResult.Refused("invalid_package")
        }
        if (ReadPolicy.isSelf(pkg)) return AllowGrantResult.Refused("self_app")
        if (isHardBlocked(pkg)) return AllowGrantResult.Refused("hard_blocked")
        if (durationMinutes <= 0) return AllowGrantResult.Refused("invalid_duration")
        val minutes = if (durationMinutes > 5) 5 else durationMinutes
        if (minutes !in ALLOWED_MINUTES) return AllowGrantResult.Refused("invalid_duration")
        val events = ArrayList<OneTaskAllowEvent>()
        val result: AllowGrantResult
        synchronized(lock) {
            val now = clock()
            expireOrRevokeLocked(now, events)
            state?.let { previous ->
                events.add(
                    OneTaskAllowEvent(
                        EVENT_REVOKED, previous.grant.packageName, previous.grant.durationMs, previous.grant.scope
                    )
                )
            }
            val ttl = minOf(minutes * 60_000L, MAX_TTL_MS)
            val grant = OneTaskAllowGrant(pkg, scope, ttl, now, now + ttl)
            state = State(grant)
            events.add(OneTaskAllowEvent(EVENT_GRANTED, pkg, ttl, scope))
            result = AllowGrantResult.Granted(grant)
        }
        for (e in events) emit(e)
        return result
    }

    /** Manual revoke or Pause/Stop. Returns true if an allow was active. */
    fun revoke(reason: String = "manual"): Boolean {
        val events = ArrayList<OneTaskAllowEvent>()
        val revoked: Boolean
        synchronized(lock) {
            val now = clock()
            expireOrRevokeLocked(now, events)
            val s = state
            revoked = s != null
            if (s != null) {
                state = null
                events.add(OneTaskAllowEvent(EVENT_REVOKED, s.grant.packageName, s.grant.durationMs, s.grant.scope))
            }
        }
        for (e in events) emit(e)
        return revoked
    }

    fun onPause(): Boolean = revoke("paused")

    fun onBridgeStopped(): Boolean = revoke("bridge_stopped")

    fun onClientAccessRevoked(): Boolean = revoke("client_revoked")

    /** Expire by time or by leaving the allowed app for longer than [AWAY_GRACE_MS]. */
    fun tick(): OneTaskAllowGrant? = current()

    fun current(): OneTaskAllowGrant? {
        val events = ArrayList<OneTaskAllowEvent>()
        val active: OneTaskAllowGrant?
        synchronized(lock) {
            expireOrRevokeLocked(clock(), events)
            active = state?.grant
        }
        for (e in events) emit(e)
        return active
    }

    fun remainingMs(): Long {
        val now = clock()
        val events = ArrayList<OneTaskAllowEvent>()
        val left: Long
        synchronized(lock) {
            expireOrRevokeLocked(now, events)
            left = state?.let { (it.grant.expiresAtMs - now).coerceAtLeast(0L) } ?: 0L
        }
        for (e in events) emit(e)
        return left
    }

    /** Called when the foreground package changes (from the accessibility service). */
    fun onForegroundChanged(packageName: String?) {
        val events = ArrayList<OneTaskAllowEvent>()
        val now = clock()
        synchronized(lock) {
            expireOrRevokeLocked(now, events)
            val s = state ?: return@synchronized
            if (packageName == s.grant.packageName) {
                s.awaySinceMs = null
            } else if (s.awaySinceMs == null) {
                s.awaySinceMs = now
            }
            expireOrRevokeLocked(now, events)
        }
        for (e in events) emit(e)
    }

    fun permitsRead(packageName: String?): Boolean {
        if (packageName.isNullOrBlank() || isHardBlocked(packageName)) return false
        val active = current() ?: return false
        return active.packageName == packageName
    }

    fun permitsControl(packageName: String?): Boolean {
        if (packageName.isNullOrBlank() || isHardBlocked(packageName)) return false
        val active = current() ?: return false
        return active.packageName == packageName && active.scope == OneTaskAllowScope.READ_AND_CONTROL
    }

    private fun expireOrRevokeLocked(now: Long, events: MutableList<OneTaskAllowEvent>) {
        val s = state ?: return
        if (now >= s.grant.expiresAtMs) {
            state = null
            events.add(OneTaskAllowEvent(EVENT_EXPIRED, s.grant.packageName, s.grant.durationMs, s.grant.scope))
            return
        }
        val away = s.awaySinceMs
        if (away != null && now - away > AWAY_GRACE_MS) {
            state = null
            events.add(OneTaskAllowEvent(EVENT_REVOKED, s.grant.packageName, s.grant.durationMs, s.grant.scope))
        }
    }
}

/** Android-side singleton; events are logged to nabdphone_oplog with package/duration/scope only. */
object OneTaskAllow {
    @Volatile private var instance: OneTaskAllowManager? = null

    fun get(ctx: Context): OneTaskAllowManager {
        instance?.let { return it }
        synchronized(this) {
            instance?.let { return it }
            val app = ctx.applicationContext
            val created = OneTaskAllowManager(onEvent = { e ->
                OperationLog.append(
                    app, e.eventName, "device",
                    "package=${e.packageName} duration_ms=${e.durationMs} scope=${e.scope.name}"
                )
            })
            instance = created
            return created
        }
    }
}
