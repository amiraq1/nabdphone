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

data class WindowChangeEffect(
    val bumpRevision: Boolean,
    val cancelApproval: Boolean
)

/**
 * Pure classifier for accessibility window events and configuration changes.
 *
 * Distinguishes real foreground application / active window changes and display rotations from
 * events emitted by our own TYPE_ACCESSIBILITY_OVERLAY (pulse orb / control indicator) or
 * inactive, unfocused SystemUI chrome (status bar / heads-up approval notifications), so
 * presenting the approval UI never spuriously bumps the revision or cancels a pending approval.
 */
class WindowChangeTracker {
    companion object {
        const val EVENT_WINDOW_STATE_CHANGED = 32   // AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        const val EVENT_WINDOWS_CHANGED = 4194304   // AccessibilityEvent.TYPE_WINDOWS_CHANGED

        fun isOwnOverlay(w: WindowModel): Boolean =
            w.type == WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY && ReadPolicy.isSelf(w.packageName)

        fun isInactiveSystemChrome(w: WindowModel): Boolean =
            w.type == WindowPolicy.TYPE_SYSTEM && !w.isActive && !w.isFocused

        /**
         * Foreground application package seen by the user, ignoring our own accessibility overlays
         * and inactive/unfocused SystemUI windows.
         */
        fun foregroundAppPackage(activeRootPackage: String?, windows: List<WindowModel>?): String? {
            if (windows != null) {
                val apps = windows.filter { it.type == WindowPolicy.TYPE_APPLICATION }
                val activeOrFocused = apps.firstOrNull { it.isActive || it.isFocused }
                if (activeOrFocused != null) return activeOrFocused.packageName
                if (apps.size == 1) return apps[0].packageName
                if (apps.isNotEmpty()) return apps.firstOrNull { !it.packageName.isNullOrBlank() }?.packageName
                return null
            }
            if (ReadPolicy.isSelf(activeRootPackage) || activeRootPackage == WindowPolicy.SYSTEM_UI_PACKAGE) {
                return null
            }
            return activeRootPackage
        }

        fun relevantWindows(windows: List<WindowModel>?): List<WindowModel>? =
            windows?.filterNot { isOwnOverlay(it) || isInactiveSystemChrome(it) }
    }

    private val lock = Any()
    private var seeded = false
    private var lastForegroundApp: String? = null
    private var lastRelevantWindows: List<WindowModel>? = null
    private var lastOrientation: Int? = null
    private var lastRotation: Int? = null

    /** Initializes baseline state (e.g. on service connect) without cancelling pending approvals. */
    fun seed(
        activeRootPackage: String?,
        windows: List<WindowModel>?,
        orientation: Int,
        rotation: Int
    ) {
        synchronized(lock) {
            seeded = true
            lastForegroundApp = foregroundAppPackage(activeRootPackage, windows)
            lastRelevantWindows = relevantWindows(windows)
            lastOrientation = orientation
            lastRotation = rotation
        }
    }

    fun onAccessibilityEvent(
        eventType: Int,
        eventPackage: String?,
        activeRootPackage: String?,
        windows: List<WindowModel>?
    ): WindowChangeEffect {
        if (eventType != EVENT_WINDOW_STATE_CHANGED && eventType != EVENT_WINDOWS_CHANGED) {
            return WindowChangeEffect(bumpRevision = false, cancelApproval = false)
        }
        synchronized(lock) {
            val fg = foregroundAppPackage(activeRootPackage, windows)
            val rel = relevantWindows(windows)
            val prevFg = lastForegroundApp
            val prevRel = lastRelevantWindows

            val fgChanged = seeded && fg != prevFg
            val relChanged = !seeded || rel == null || prevRel == null || rel != prevRel

            seeded = true
            lastForegroundApp = fg
            lastRelevantWindows = rel

            if (eventType == EVENT_WINDOWS_CHANGED) {
                if (!fgChanged && !relChanged) {
                    return WindowChangeEffect(bumpRevision = false, cancelApproval = false)
                }
                return WindowChangeEffect(bumpRevision = true, cancelApproval = fgChanged)
            }

            // Ignore our own overlay (not MainActivity) and inactive/unfocused SystemUI windows
            // (e.g. approval notification banners) when relevant windows and foreground app are unchanged.
            val isOwnOverlayEvent = ReadPolicy.isSelf(eventPackage) &&
                windows != null &&
                windows.none { it.type == WindowPolicy.TYPE_APPLICATION && ReadPolicy.isSelf(it.packageName) }
            val isInactiveSystemUiEvent = eventPackage == WindowPolicy.SYSTEM_UI_PACKAGE &&
                windows != null &&
                windows.none { it.type == WindowPolicy.TYPE_SYSTEM && (it.isActive || it.isFocused) }

            if ((isOwnOverlayEvent || isInactiveSystemUiEvent) && !fgChanged && !relChanged) {
                return WindowChangeEffect(bumpRevision = false, cancelApproval = false)
            }

            return WindowChangeEffect(bumpRevision = true, cancelApproval = fgChanged)
        }
    }

    fun onConfigurationChanged(orientation: Int, rotation: Int): WindowChangeEffect {
        synchronized(lock) {
            val rotated = (lastOrientation != null && lastOrientation != orientation) ||
                (lastRotation != null && lastRotation != rotation)
            lastOrientation = orientation
            lastRotation = rotation
            return WindowChangeEffect(bumpRevision = true, cancelApproval = rotated)
        }
    }
}