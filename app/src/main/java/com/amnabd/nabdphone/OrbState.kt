package com.amnabd.nabdphone

import java.util.Locale

/** Visual states of the fireball orb character. Pure, JVM-testable. */
enum class OrbVisualState { HIDDEN, IDLE, READING, ACTIVE_CONTROL, APPROVAL, PAUSED }

/** Inputs derived from the app's existing state sources (Prefs, LocalServer, ApprovalGate, sink). */
data class OrbVisualInputs(
    val orbEnabled: Boolean = false,
    val bridgeRunning: Boolean = false,
    val paused: Boolean = false,
    val activeToolName: String? = null,
    val isControlAction: Boolean = false,
    val pendingApproval: Boolean = false,
    val expandedByTap: Boolean = false
)

/** Tools that put the character in READING mode (hands on the laptop, soft pulse). */
val ORB_READING_TOOLS: Set<String> = setOf("phone_get_tree", "phone_get_notifications", "phone_preview_command")

fun isOrbReadingTool(tool: String?): Boolean =
    tool?.trim()?.lowercase(Locale.ROOT) in ORB_READING_TOOLS

/**
 * Single source of truth for what the character shows.
 * Priority: orb disabled -> HIDDEN; pending approval -> APPROVAL; paused -> PAUSED;
 * bridge stopped -> HIDDEN; control action -> ACTIVE_CONTROL; reading tool -> READING; else IDLE.
 */
fun deriveOrbVisualState(inputs: OrbVisualInputs): OrbVisualState = when {
    !inputs.orbEnabled -> OrbVisualState.HIDDEN
    inputs.pendingApproval -> OrbVisualState.APPROVAL
    inputs.paused -> OrbVisualState.PAUSED
    !inputs.bridgeRunning -> OrbVisualState.HIDDEN
    inputs.isControlAction -> OrbVisualState.ACTIVE_CONTROL
    isOrbReadingTool(inputs.activeToolName) -> OrbVisualState.READING
    else -> OrbVisualState.IDLE
}

/** True while the capsule shows the compact character only (no text / no button). */
fun isOrbCompact(visual: OrbVisualState, expandedByTap: Boolean): Boolean = when (visual) {
    OrbVisualState.HIDDEN, OrbVisualState.APPROVAL, OrbVisualState.ACTIVE_CONTROL -> false
    OrbVisualState.IDLE, OrbVisualState.READING, OrbVisualState.PAUSED -> !expandedByTap
}

/** True when the capsule is wide (text + Pause/Resume button or approval card). */
fun isOrbExpanded(visual: OrbVisualState, expandedByTap: Boolean): Boolean = when (visual) {
    OrbVisualState.HIDDEN -> false
    OrbVisualState.APPROVAL, OrbVisualState.ACTIVE_CONTROL -> true
    OrbVisualState.IDLE, OrbVisualState.READING, OrbVisualState.PAUSED -> expandedByTap
}

/** Pause/Resume button is shown in the expanded control view and while a control action runs. */
fun shouldShowOrbPauseButton(visual: OrbVisualState, expandedByTap: Boolean): Boolean = when (visual) {
    OrbVisualState.ACTIVE_CONTROL -> true
    OrbVisualState.IDLE, OrbVisualState.READING, OrbVisualState.PAUSED -> expandedByTap
    else -> false
}

// ---- Tap-to-expand quick view with 4 s auto-collapse ----

const val ORB_AUTO_COLLAPSE_MS = 4000L

data class OrbExpansion(val expanded: Boolean = false, val toggledAtMs: Long = 0L)

fun toggleOrbExpansion(current: OrbExpansion, nowMs: Long): OrbExpansion =
    if (current.expanded) OrbExpansion(false, nowMs) else OrbExpansion(true, nowMs)

fun orbExpansionAt(
    state: OrbExpansion,
    nowMs: Long,
    autoCollapseMs: Long = ORB_AUTO_COLLAPSE_MS
): OrbExpansion {
    if (!state.expanded) return state
    return if (nowMs - state.toggledAtMs >= autoCollapseMs) OrbExpansion(false, nowMs) else state
}

// ---- Approve/deny guard ----

/**
 * True only when an orb approve/deny tap may decide the request currently
 * displayed: the 450ms injected-tap guard has expired, the displayed
 * request is still the queue's pending request, and it has not expired.
 * Any mismatch refuses the decision; it never falls back to another request.
 */
fun orbApprovalDecisionAllowed(
    displayedRequestId: String?,
    currentPendingRequestId: String?,
    currentPendingExpiresAtMs: Long?,
    nowWallMs: Long,
    uptimeNowMs: Long,
    touchGuardUntilUptimeMs: Long
): Boolean =
    uptimeNowMs >= touchGuardUntilUptimeMs &&
        !displayedRequestId.isNullOrBlank() &&
        displayedRequestId == currentPendingRequestId &&
        currentPendingExpiresAtMs != null &&
        nowWallMs < currentPendingExpiresAtMs

// ---- Approval countdown ----

fun orbApprovalRemainingMs(expiresAtMs: Long, nowMs: Long): Long =
    (expiresAtMs - nowMs).coerceAtLeast(0L)

fun orbApprovalFraction(remainingMs: Long, ttlMs: Long = 60_000L): Float {
    if (ttlMs <= 0L) return 0f
    return (remainingMs.toFloat() / ttlMs.toFloat()).coerceIn(0f, 1f)
}

// ---- Window sizing / placement around the camera cutout ----

data class OrbSizeDp(val widthDp: Float, val heightDp: Float)

/**
 * Target window size in dp for the current state. APPROVAL is capped by the screen width so the
 * card never runs off a narrow display.
 */
fun orbWindowSizeDp(visual: OrbVisualState, expandedByTap: Boolean, screenWidthDp: Float): OrbSizeDp {
    val sw = if (screenWidthDp.isFinite() && screenWidthDp > 0f) screenWidthDp else 360f
    fun cap(w: Float): Float = w.coerceAtMost((sw - 16f).coerceAtLeast(120f))
    return when (visual) {
        OrbVisualState.HIDDEN -> OrbSizeDp(0f, 0f)
        OrbVisualState.APPROVAL -> OrbSizeDp(cap(340f), 164f)
        OrbVisualState.ACTIVE_CONTROL -> OrbSizeDp(cap(300f), 64f)
        OrbVisualState.READING ->
            if (expandedByTap) OrbSizeDp(cap(300f), 64f) else OrbSizeDp(140f, 48f)
        OrbVisualState.IDLE, OrbVisualState.PAUSED ->
            if (expandedByTap) OrbSizeDp(cap(300f), 64f) else OrbSizeDp(128f, 48f)
    }
}

/**
 * Top edge of the capsule: just below the camera cutout when one is present, otherwise below the
 * status bar, so it sits around the front camera without covering app search bars or buttons.
 */
fun orbTopOffsetPx(cutoutBottomPx: Int, statusBarHeightPx: Int, gapPx: Float): Float {
    val safeBottom = maxOf(cutoutBottomPx.coerceAtLeast(0), statusBarHeightPx.coerceAtLeast(0))
    val gap = if (gapPx.isFinite() && gapPx > 0f) gapPx else 0f
    return safeBottom.toFloat() + gap
}
