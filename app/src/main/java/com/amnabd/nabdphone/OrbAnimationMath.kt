package com.amnabd.nabdphone

import kotlin.math.PI
import kotlin.math.sin

/**
 * Pure frame math for the fireball character (hands typing, flame tongues, blinking, sparks).
 * Every function is deterministic, has no Android imports and is unit-tested on the JVM.
 * All alpha/position outputs are clamped to [0f, 1f].
 */
object OrbAnimationMath {
    /** Hands alternate at 5 Hz (within the 4–6 Hz target). */
    const val TYPING_HZ = 5f
    const val TYPING_PERIOD_MS = 1000f / TYPING_HZ
    /** Eyes blink once every 4 s (within the 3–5 s target). */
    const val BLINK_PERIOD_MS = 4000f
    const val BLINK_DURATION_MS = 160f
    const val SPARK_LIFETIME_MS = 900f
    private const val TWO_PI = (PI * 2.0).toFloat()

    /**
     * Alternating hand offset in [-1, 1]: left hand positive, right hand negative (opposite phase).
     * Reduced motion returns 0 so the character stays still.
     */
    fun handOffset(phaseMs: Float, leftHand: Boolean, reducedMotion: Boolean): Float {
        if (reducedMotion) return 0f
        val p = safePhase(phaseMs)
        val v = sin(p / TYPING_PERIOD_MS * TWO_PI).toFloat().coerceIn(-1f, 1f)
        return if (leftHand) v else -v
    }

    /**
     * Eyelid closure in [0, 1]: 0 = eyes open, 1 = fully closed. One blink per [BLINK_PERIOD_MS].
     * Reduced motion keeps the eyes open (0).
     */
    fun blinkAmount(timeMs: Float, reducedMotion: Boolean): Float {
        if (reducedMotion) return 0f
        val t = safePhase(timeMs) % BLINK_PERIOD_MS
        val v = if (t >= BLINK_DURATION_MS) {
            0f
        } else {
            val half = BLINK_DURATION_MS / 2f
            if (t <= half) (t / half) else ((BLINK_DURATION_MS - t) / half)
        }
        return v.coerceIn(0f, 1f)
    }

    /** Flame tongue sway in [-1, 1] with a different phase/period per tongue; reduced -> 0. */
    fun flameSway(phaseMs: Float, index: Int, reducedMotion: Boolean): Float {
        if (reducedMotion) return 0f
        val p = safePhase(phaseMs)
        val period = 620f + (index.coerceAtLeast(0) % 5) * 130f
        val phase = index * 1.7f
        return sin(p / period * TWO_PI + phase).toFloat().coerceIn(-1f, 1f)
    }

    /** Slow breathing scale around 1.0 (1 ± 0.035); reduced motion -> 1. */
    fun breathScale(phaseMs: Float, reducedMotion: Boolean): Float {
        if (reducedMotion) return 1f
        val p = safePhase(phaseMs)
        return 1f + sin(p / 2600f * TWO_PI).toFloat() * 0.035f
    }

    /** Soft pulse in [0, 1] used by the READING state ring; reduced motion -> 0. */
    fun readingPulse(phaseMs: Float, reducedMotion: Boolean): Float {
        if (reducedMotion) return 0f
        val p = safePhase(phaseMs)
        return ((sin(p / 900f * TWO_PI).toFloat() + 1f) / 2f).coerceIn(0f, 1f)
    }

    data class Spark(val xNorm: Float, val yNorm: Float, val alpha: Float, val size: Float)

    /**
     * One rising spark. [xNorm] is the horizontal travel fraction, [yNorm] the vertical rise
     * (1 at the bottom, 0 at the top), [alpha] fades to 0, [size] shrinks. All in [0, 1].
     */
    fun spark(phaseMs: Float, index: Int, count: Int = 3, reducedMotion: Boolean): Spark {
        if (reducedMotion || count <= 0) return Spark(0.5f, 0f, 0f, 0f)
        val n = count.coerceIn(1, 8)
        val lifetime = SPARK_LIFETIME_MS
        val shifted = safePhase(phaseMs) + index * (lifetime / n)
        val t = ((shifted % lifetime) + lifetime) % lifetime
        val p = (t / lifetime).coerceIn(0f, 1f)
        val sway = sin(p * TWO_PI + index * 1.3f).toFloat()
        val xNorm = (0.5f + sway * 0.22f * p).coerceIn(0f, 1f)
        val yNorm = (1f - p).coerceIn(0f, 1f)
        val fade = (1f - p).coerceIn(0f, 1f)
        val pulse = (0.65f + 0.35f * sin(p * PI.toFloat())).coerceIn(0f, 1f)
        val alpha = (fade * pulse).coerceIn(0f, 1f)
        val size = (0.35f + 0.65f * (1f - p)).coerceIn(0f, 1f)
        return Spark(xNorm, yNorm, alpha, size)
    }

    /** Guards NaN/infinite/negative time inputs; wraps to a 60 s loop like the previous orb. */
    fun safePhase(phaseMs: Float): Float {
        if (!phaseMs.isFinite()) return 0f
        val wrapped = phaseMs % 60_000f
        return if (wrapped < 0f) wrapped + 60_000f else wrapped
    }

    /** Clamp helper for animation values that may be NaN/infinite. */
    fun safeFraction(value: Float): Float = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
}
