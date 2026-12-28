package com.amnabd.nabdphone

import android.annotation.SuppressLint
import android.content.Context

/**
 * [PairingSessionState] in SharedPreferences, written with commit() in a single edit so the
 * session id, issued-at and claim land atomically and synchronously. A missing session id
 * reads as no live session — including state left by builds that bound claims to issued-at,
 * whose claim must not resurrect; the legacy key is removed on every write.
 */
class PrefsPairingStateStore(ctx: Context) : PairingStateStore {
    private val appCtx: Context = ctx.applicationContext

    override fun read(): PairingSessionState? {
        val prefs = Prefs.prefs(appCtx)
        val sessionId = prefs.getString(Prefs.KEY_PAIRING_SESSION_ID, null)?.takeIf { it.isNotBlank() }
            ?: return null
        return PairingSessionState(
            sessionId = sessionId,
            issuedAtMs = prefs.getLong(Prefs.KEY_PAIRING_ISSUED_AT, 0L),
            claimClientId = prefs.getString(Prefs.KEY_PAIRING_CLAIM_CLIENT, null)
        )
    }

    @SuppressLint("ApplySharedPref") // commit(): the claim must be durable before approval is granted
    override fun write(state: PairingSessionState?): Boolean {
        val edit = Prefs.prefs(appCtx).edit()
            .remove(Prefs.KEY_PAIRING_CLAIM_ISSUED_AT_LEGACY)
        if (state == null) {
            edit.remove(Prefs.KEY_PAIRING_SESSION_ID)
                .remove(Prefs.KEY_PAIRING_ISSUED_AT)
                .remove(Prefs.KEY_PAIRING_CLAIM_CLIENT)
        } else {
            edit.putString(Prefs.KEY_PAIRING_SESSION_ID, state.sessionId)
                .putLong(Prefs.KEY_PAIRING_ISSUED_AT, state.issuedAtMs)
            if (state.claimClientId == null) {
                edit.remove(Prefs.KEY_PAIRING_CLAIM_CLIENT)
            } else {
                edit.putString(Prefs.KEY_PAIRING_CLAIM_CLIENT, state.claimClientId)
            }
        }
        return edit.commit()
    }
}
