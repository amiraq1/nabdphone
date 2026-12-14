package com.amnabd.nabdphone

import java.util.Locale

/**
 * Pure choice of what the pairing card shows. A code is shown only while its session is valid
 * AND the pairing window is open; a stored code behind a closed window is shown as expired.
 */
object PairingDisplay {
    data class Model(val state: PairingSession.State, val countdown: String?)

    fun of(session: PairingSession, windowOpen: Boolean, nowMs: Long): Model {
        val raw = session.state(nowMs)
        val shown = when {
            windowOpen -> raw
            raw == PairingSession.State.NONE -> PairingSession.State.NONE
            else -> PairingSession.State.EXPIRED
        }
        val countdown = if (shown == PairingSession.State.VALID) countdown(session.remainingMs(nowMs)) else null
        return Model(shown, countdown)
    }

    /** m:ss, rounded down to whole seconds, never negative. */
    fun countdown(remainingMs: Long): String {
        val secs = (remainingMs / 1000).coerceAtLeast(0)
        return String.format(Locale.ROOT, "%d:%02d", secs / 60, secs % 60)
    }
}
