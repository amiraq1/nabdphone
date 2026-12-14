package com.amnabd.nabdphone

import java.util.concurrent.atomic.AtomicLong

/**
 * Counter compared before and after a read: if it moved, the window or the policy changed and the
 * read is refused as window_changed. Preference changes only count when the key is a policy key,
 * so operation-log or pairing writes during a read cannot cause a false refusal.
 */
class WindowRevision {
    private val value = AtomicLong(0)

    fun get(): Long = value.get()
    fun bump() { value.incrementAndGet() }

    fun onPreferenceChanged(key: String?) {
        if (Prefs.isPolicyKey(key)) bump()
    }
}