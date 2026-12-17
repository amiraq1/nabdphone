package com.amnabd.nabdphone

/**
 * Pure timeline math for the first-run onboarding mascot. No Android imports, so the whole file
 * runs on the JVM and is covered by OnboardingMotionStateTest.
 *
 * The timeline, by elapsed time:
 *  - EMERGE 0..700ms   : a glowing amber dot grows into its final size and brightness.
 *  - MORPH 700..1500ms : the dot becomes the fireball character (flame, eyes, hands, laptop).
 *  - FLOAT after 1500ms: settled character with a gentle vertical bob.
 *
 * [morphProgress] is the only value that decides whether the character exists at all: it is 0 for
 * the whole of EMERGE (so the mascot is a pure glowing dot, never a half-drawn character) and
 * ramps 0..1 across MORPH. [dotScale]/[glowAlpha] only cover the dot's emergence growth.
 *
 * Every function is total: negative, huge and non-finite inputs are clamped to a sane value.
 */
object OnboardingMotionState {
    /** End of the growing-dot phase. */
    const val EMERGE_MS = 700L
    /** Bubble stays hidden until this long, then fades in as the character forms. */
    const val BUBBLE_INTRO_MS = 1100L
    /** End of the dot-to-character morph; after this the character is fully formed. */
    const val MORPH_END_MS = 1500L
    /** Bubble text stays put for this long before advancing to the next message. */
    const val BUBBLE_INTERVAL_MS = 2500L
    /** Vertical slide distance for a new bubble, in dp. */
    const val BUBBLE_SLIDE_DP = 12f
    /** Whole-speech-bubble transition duration, in ms. */
    const val BUBBLE_SLIDE_MS = 350L
    /** Vertical bob amplitude in dp. */
    const val FLOAT_AMPLITUDE_DP = 6f
    /** Bob period in ms (about 3.2s). */
    const val FLOAT_PERIOD_MS = 3200L
    /** When the title/subtitle/CTA start fading in. */
    const val CONTENT_FADE_START_MS = 1200L
    /** When the title/subtitle/CTA finish fading in. */
    const val CONTENT_FADE_END_MS = 1700L

    private const val TWO_PI = 2.0 * Math.PI

    /** Stage of the introduction at a given elapsed time. */
    enum class Phase { EMERGE, MORPH, FLOAT }

    /** Smooth 0..1 ease-out for a clamped 0..1 input. */
    private fun smoothstep(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    /** Phase at [elapsedMs] ms: EMERGE [0, EMERGE_MS), MORPH [EMERGE_MS, MORPH_END_MS), FLOAT after. */
    fun phaseAt(elapsedMs: Long, reducedMotion: Boolean): Phase {
        if (reducedMotion) return Phase.FLOAT
        if (elapsedMs < 0L) return Phase.EMERGE
        if (elapsedMs < EMERGE_MS) return Phase.EMERGE
        if (elapsedMs < MORPH_END_MS) return Phase.MORPH
        return Phase.FLOAT
    }

    /**
     * Dot-to-character morph in 0..1.
     *
     *  - 0 for the whole of EMERGE and at/before 0 (pure glowing dot, no character).
     *  - ramps 0..1 across MORPH ([EMERGE_MS] .. [MORPH_END_MS]).
     *  - 1 from [MORPH_END_MS] on (fully formed character).
     *
     * Reduced motion starts already fully formed (1). Negative time is 0. Never exceeds 0..1.
     */
    fun morphProgress(elapsedMs: Long, reducedMotion: Boolean): Float {
        if (reducedMotion) return 1f
        if (elapsedMs <= 0L) return 0f
        if (elapsedMs < EMERGE_MS) return 0f
        if (elapsedMs >= MORPH_END_MS) return 1f
        val t = ((elapsedMs - EMERGE_MS).toFloat() / (MORPH_END_MS - EMERGE_MS)).coerceIn(0f, 1f)
        return smoothstep(t)
    }

    /**
     * Glow/dot emergence progress in 0..1: the dot grows during EMERGE, then settles to a
     * lower value while the character is formed. Reduced motion is 1 immediately.
     */
    fun dotScale(elapsedMs: Long, reducedMotion: Boolean): Float {
        if (reducedMotion) return 1f
        if (elapsedMs <= 0L) return 0f
        if (elapsedMs < EMERGE_MS) {
            return smoothstep((elapsedMs.toFloat() / EMERGE_MS.toFloat()).coerceIn(0f, 1f))
        }
        // Glow persists at a lower value once the character exists, so the dot does not pop.
        val settle = (1f - 0.25f * smoothstep(
            ((elapsedMs - EMERGE_MS).toFloat() / (MORPH_END_MS - EMERGE_MS)).coerceIn(0f, 1f)
        ))
        return settle.coerceIn(0.75f, 1f)
    }

    /**
     * Halo (outer glow) alpha in 0..1. Reduced motion is a static, fully visible halo.
     */
    fun glowAlpha(elapsedMs: Long, reducedMotion: Boolean): Float {
        if (reducedMotion) return 1f
        if (elapsedMs <= 0L) return 0f
        if (elapsedMs < EMERGE_MS) {
            return smoothstep((elapsedMs.toFloat() / EMERGE_MS.toFloat()).coerceIn(0f, 1f))
        }
        // The halo stays visible but gently settles as the character appears.
        val t = ((elapsedMs - EMERGE_MS).toFloat() / (MORPH_END_MS - EMERGE_MS)).coerceIn(0f, 1f)
        return (1f - 0.35f * smoothstep(t)).coerceIn(0.65f, 1f)
    }

    /**
     * Vertical bob offset in dp. Sine with a 6dp amplitude and 3200ms period, only after FLOAT
     * (so it is exactly 0 during EMERGE/MORPH). Reduced motion and non-positive time give 0.
     * Never goes negative by more than -amplitude and never beyond +amplitude.
     */
    fun floatOffsetDp(elapsedMs: Long, reducedMotion: Boolean): Float {
        if (reducedMotion || elapsedMs < MORPH_END_MS) return 0f
        val t = (elapsedMs - MORPH_END_MS).toFloat()
        if (t.isNaN() || t.isInfinite()) return 0f
        val radians = t / FLOAT_PERIOD_MS.toFloat() * TWO_PI.toFloat()
        if (radians.isInfinite()) return 0f
        return Math.sin(radians.toDouble()).toFloat() * FLOAT_AMPLITUDE_DP
    }

    /**
     * Which bubble to show: the first one from MORPH end, then one every 2500ms, wrapping.
     * Reduced motion always returns 0. Bubble count <= 0 returns 0 safely.
     */
    fun bubbleIndexAt(elapsedMs: Long, bubbleCount: Int, reducedMotion: Boolean): Int {
        if (reducedMotion || bubbleCount <= 0) return 0
        if (elapsedMs < MORPH_END_MS) return 0
        val steps = ((elapsedMs - MORPH_END_MS) / BUBBLE_INTERVAL_MS).toInt()
        if (steps <= 0) return 0
        return steps % bubbleCount
    }

    /**
     * Bubble alpha ramp: 0 until BUBBLE_INTRO_MS (1100), smoothstep to 1 at MORPH_END_MS (1500),
     * 1 after. Reduced motion is 1 immediately. Negative time is 0. Never exceeds 0..1.
     */
    fun bubbleIntroAlpha(elapsedMs: Long, reducedMotion: Boolean): Float {
        if (reducedMotion) return 1f
        if (elapsedMs < BUBBLE_INTRO_MS) return 0f
        if (elapsedMs >= MORPH_END_MS) return 1f
        val t = ((elapsedMs - BUBBLE_INTRO_MS).toFloat() /
            (MORPH_END_MS - BUBBLE_INTRO_MS)).coerceIn(0f, 1f)
        return smoothstep(t)
    }

    /**
     * Title/subtitle/CTA fade progress in 0..1, ramping from CONTENT_FADE_START_MS to
     * CONTENT_FADE_END_MS. Reduced motion is 1 immediately. Buttons stay enabled from frame 0;
     * this only changes alpha.
     */
    fun contentAlpha(elapsedMs: Long, reducedMotion: Boolean): Float {
        if (reducedMotion) return 1f
        if (elapsedMs <= CONTENT_FADE_START_MS) return 0f
        if (elapsedMs >= CONTENT_FADE_END_MS) return 1f
        val t = ((elapsedMs - CONTENT_FADE_START_MS).toFloat() /
            (CONTENT_FADE_END_MS - CONTENT_FADE_START_MS)).coerceIn(0f, 1f)
        return smoothstep(t)
    }
}