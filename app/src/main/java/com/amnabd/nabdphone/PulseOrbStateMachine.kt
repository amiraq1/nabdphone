package com.amnabd.nabdphone

import java.util.Locale
import kotlin.math.roundToInt

enum class OrbAnimation { HIDDEN, WAIT, TAP, TYPE, SCROLL, OPEN_APP }

enum class OrbHideReason {
    PAUSE,
    REVOKE,
    GUARD_TRIGGER,
    SENSITIVE_APP,
    SYSTEM_UI,
    POLICY_REFUSAL,
    DETACH,
    DISABLED,
    ACTION_COMPLETE,
    ANIMATION_FAILED
}

data class OrbPoint(val x: Float, val y: Float)

data class OrbConditions(
    val paused: Boolean = false,
    val controlEnabled: Boolean = true,
    val orbOn: Boolean = true,
    val foregroundPackage: String? = null,
    val extraSensitive: List<String> = emptyList(),
    val guardTriggered: Boolean = false,
    val detached: Boolean = false
)

data class OrbState(
    val visible: Boolean = false,
    val animation: OrbAnimation = OrbAnimation.HIDDEN,
    val reducedMotion: Boolean = false,
    val hideReason: OrbHideReason? = null,
    val target: OrbPoint? = null,
    val direction: ScrollDirection? = null
) {
    val animates: Boolean get() = visible && !reducedMotion
}

sealed interface OrbEvent {
    data class Action(
        val tool: String,
        val target: OrbPoint? = null,
        val direction: ScrollDirection? = null,
        val reducedMotion: Boolean? = null
    ) : OrbEvent

    data class Check(val conditions: OrbConditions) : OrbEvent
    data class Hide(val reason: OrbHideReason) : OrbEvent
    data class ReducedMotion(val reduced: Boolean) : OrbEvent
    data object Complete : OrbEvent
}

/** Pure JVM rules for the pulse orb: tool mapping, reducer, hide reasons, reduced motion and bounds. */
object PulseOrbStateMachine {
    fun animationFor(tool: String?): OrbAnimation = when (tool?.trim()?.lowercase(Locale.ROOT)) {
        "phone_click", "click", "tap" -> OrbAnimation.TAP
        "phone_type", "type" -> OrbAnimation.TYPE
        "phone_scroll", "scroll" -> OrbAnimation.SCROLL
        "phone_open_app", "open_app" -> OrbAnimation.OPEN_APP
        "phone_wait", "wait", "idle", "", null -> OrbAnimation.WAIT
        else -> OrbAnimation.WAIT
    }

    fun hideReason(conditions: OrbConditions): OrbHideReason? = when {
        conditions.paused -> OrbHideReason.PAUSE
        conditions.detached -> OrbHideReason.DETACH
        !conditions.controlEnabled || !conditions.orbOn -> OrbHideReason.DISABLED
        conditions.guardTriggered -> OrbHideReason.GUARD_TRIGGER
        conditions.foregroundPackage == WindowPolicy.SYSTEM_UI_PACKAGE -> OrbHideReason.SYSTEM_UI
        ReadPolicy.isSelf(conditions.foregroundPackage) -> OrbHideReason.SENSITIVE_APP
        SensitiveApps.isSensitive(conditions.foregroundPackage, conditions.extraSensitive) -> OrbHideReason.SENSITIVE_APP
        else -> null
    }

    fun start(
        animation: OrbAnimation,
        reducedMotion: Boolean,
        target: OrbPoint?,
        direction: ScrollDirection? = null
    ): OrbState = OrbState(
        visible = animation != OrbAnimation.HIDDEN,
        animation = animation,
        reducedMotion = reducedMotion,
        hideReason = null,
        target = target,
        direction = direction
    )

    fun hide(state: OrbState, reason: OrbHideReason): OrbState = OrbState(
        visible = false,
        animation = OrbAnimation.HIDDEN,
        reducedMotion = state.reducedMotion,
        hideReason = reason,
        target = null,
        direction = null
    )

    fun reduce(state: OrbState, event: OrbEvent): OrbState = when (event) {
        is OrbEvent.Action -> start(
            animationFor(event.tool),
            event.reducedMotion ?: state.reducedMotion,
            event.target,
            event.direction
        )
        is OrbEvent.Check -> hideReason(event.conditions)?.let { hide(state, it) } ?: state
        is OrbEvent.Hide -> hide(state, event.reason)
        is OrbEvent.ReducedMotion -> state.copy(reducedMotion = event.reduced)
        OrbEvent.Complete -> if (state.visible) hide(state, OrbHideReason.ACTION_COMPLETE) else state
    }

    /** Animator duration scale 0 (or invalid) means reduced motion: static orb, no bobbing or travel. */
    fun reducedMotionFor(animatorDurationScale: Float): Boolean =
        animatorDurationScale.isNaN() || !(animatorDurationScale > 0f)

    fun scaledDurationMs(baseMs: Long, animatorDurationScale: Float): Long {
        if (reducedMotionFor(animatorDurationScale)) return 0L
        return (baseMs * animatorDurationScale).toLong().coerceAtLeast(1L)
    }

    /** Total overlay window size (body + arms + ripple room), capped by the smaller screen edge. */
    fun orbSizePx(density: Float, screenWidth: Int, screenHeight: Int): Float {
        val d = if (density > 0f && !density.isNaN()) density else 1f
        val base = 72f * d
        val w = screenWidth.coerceAtLeast(1).toFloat()
        val h = screenHeight.coerceAtLeast(1).toFloat()
        val bound = minOf(w, h) * 0.25f
        return base.coerceAtMost(bound).coerceAtLeast(1f)
    }

    fun defaultCenter(screenWidth: Int, screenHeight: Int, size: Float, margin: Float): OrbPoint =
        clampCenter(screenWidth / 2f, screenHeight * 0.18f, size, screenWidth, screenHeight, margin)

    fun resolveCenter(
        animation: OrbAnimation,
        requested: OrbPoint?,
        screenWidth: Int,
        screenHeight: Int,
        size: Float,
        margin: Float
    ): OrbPoint {
        val raw = when (animation) {
            OrbAnimation.OPEN_APP -> OrbPoint(screenWidth / 2f, screenHeight / 2f)
            OrbAnimation.WAIT -> requested ?: defaultCenter(screenWidth, screenHeight, size, margin)
            else -> requested ?: defaultCenter(screenWidth, screenHeight, size, margin)
        }
        return clampCenter(raw.x, raw.y, size, screenWidth, screenHeight, margin)
    }

    /** Clamps the orb center (physical screen coordinates) so the whole window stays inside the display. */
    fun clampCenter(
        x: Float,
        y: Float,
        size: Float,
        screenWidth: Int,
        screenHeight: Int,
        margin: Float
    ): OrbPoint {
        val sw = screenWidth.coerceAtLeast(1).toFloat()
        val sh = screenHeight.coerceAtLeast(1).toFloat()
        val half = size.coerceAtLeast(1f) / 2f
        val safeMargin = margin.coerceAtLeast(0f)
        val minX = half + safeMargin
        val maxX = sw - half - safeMargin
        val minY = half + safeMargin
        val maxY = sh - half - safeMargin
        val safeX = if (x.isFinite()) x else sw / 2f
        val safeY = if (y.isFinite()) y else sh / 2f
        val cx = if (maxX < minX) sw / 2f else safeX.coerceIn(minX, maxX)
        val cy = if (maxY < minY) sh / 2f else safeY.coerceIn(minY, maxY)
        return OrbPoint(cx, cy)
    }

    /**
     * Converts a physical left edge to the WindowManager x offset for Gravity.START.
     * In RTL, START resolves to RIGHT: the platform places the window at
     * `display.right - x - width`, so a positive x moves it left from the right edge.
     */
    fun layoutOffsetX(physicalLeft: Float, size: Float, screenWidth: Int, rtl: Boolean): Int {
        val sw = screenWidth.coerceAtLeast(1).toFloat()
        val maxLeft = (sw - size).coerceAtLeast(0f)
        val left = if (physicalLeft.isFinite()) physicalLeft.coerceIn(0f, maxLeft) else 0f
        val offset = if (rtl) maxLeft - left else left
        return offset.roundToInt()
    }
}

object OrbGate {
    fun allowOwnOverlay(indicatorOn: Boolean, orbOn: Boolean): Boolean = indicatorOn || orbOn
}

/** Optional fire-and-forget sink used by [AndroidControlDriver]; the default implementation does nothing. */
interface PulseOrbSink {
    fun onTap(x: Int, y: Int) {}
    fun onType(x: Int, y: Int) {}
    fun onScroll(direction: ScrollDirection, x: Int?, y: Int?) {}
    fun onOpenApp() {}
    fun onWait(ms: Long) {}

    companion object {
        val NONE: PulseOrbSink = object : PulseOrbSink {}
    }
}
