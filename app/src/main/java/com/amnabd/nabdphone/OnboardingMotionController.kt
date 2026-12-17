package com.amnabd.nabdphone

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.TextView

/**
 * Owns the onboarding mascot timeline so MainActivity stays minimal.
 *
 * Runs a Choreographer/Handler frame loop while onboarding is visible. On [stop] all callbacks are
 * removed and views are snapped to a sane static state (idempotent). No reference cycles beyond the
 * views passed in, and the primary button is never disabled by this controller.
 */
class OnboardingMotionController(
    private val mascot: OnboardingMascotView,
    private val bubble: TextView,
    private val bubbleTexts: List<CharSequence>,
    private val title: View,
    private val subtitle: View,
    private val primary: View,
    private val reducedMotion: Boolean
) {
    companion object {
        /** Frame cadence while animating. */
        private const val FRAME_DELAY_MS = 16L
        /** Fade/slide window for one bubble swap, in ms. */
        private const val BUBBLE_FADE_MS = OnboardingMotionState.BUBBLE_SLIDE_MS
    }

    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var startedAtMs = 0L

    // Bubble transition bookkeeping. While [bubbleTransitionMs] > 0 the current swap is running.
    private var bubbleIndexAt = 0
    private var bubbleTransitionMs = -1L
    private var bubbleSwapDone = false
    private var bubbleTargetIndex = 0

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            val elapsed = SystemClock.uptimeMillis() - startedAtMs
            renderFrame(elapsed)
            if (running) handler.postDelayed(this, FRAME_DELAY_MS)
        }
    }

    /**
     * Starts (or restarts) the intro. When [settledOnly] is true, or reduced motion is on, the
     * final static frame is applied immediately and no timers are started.
     */
    fun start(settledOnly: Boolean) {
        stop()
        if (reducedMotion || settledOnly) {
            applyFinalState()
            return
        }
        // Begin cleanly at elapsed 0: settled mascot is the dot, content alpha 0, bubble invisible.
        startedAtMs = SystemClock.uptimeMillis()
        bubbleIndexAt = OnboardingMotionState.bubbleIndexAt(0L, bubbleTexts.size, reducedMotion)
        bubbleTargetIndex = bubbleIndexAt
        bubbleTransitionMs = -1L
        bubbleSwapDone = false
        bubble.text = bubbleTexts.getOrNull(bubbleIndexAt) ?: ""
        bubble.alpha = 0f
        bubble.translationY = 0f
        renderFrame(0L)
        running = true
        handler.postDelayed(tickRunnable, FRAME_DELAY_MS)
    }

    /** Stops timers, leaves views in a sane static state. Idempotent. */
    fun stop() {
        running = false
        handler.removeCallbacks(tickRunnable)
        // Snap everything to a sane state without restarting an animation.
        val elapsed = if (startedAtMs > 0L) {
            SystemClock.uptimeMillis() - startedAtMs
        } else {
            OnboardingMotionState.MORPH_END_MS + OnboardingMotionState.FLOAT_PERIOD_MS
        }
        mascot.render(elapsed, reducedMotion)
        title.alpha = 1f
        subtitle.alpha = 1f
        primary.alpha = 1f
        primary.isEnabled = true
        val index = if (bubbleTexts.isEmpty()) 0 else
            OnboardingMotionState.bubbleIndexAt(elapsed, bubbleTexts.size, reducedMotion)
        bubble.text = bubbleTexts.getOrNull(index) ?: ""
        bubble.alpha = 1f
        bubble.translationY = 0f
        bubbleIndexAt = index
        bubbleTransitionMs = -1L
        bubbleSwapDone = false
        bubbleTargetIndex = index
        startedAtMs = 0L
    }

    private fun applyFinalState() {
        mascot.render(OnboardingMotionState.MORPH_END_MS + OnboardingMotionState.FLOAT_PERIOD_MS, reducedMotion)
        title.alpha = 1f
        subtitle.alpha = 1f
        primary.alpha = 1f
        primary.isEnabled = true
        if (bubbleTexts.isNotEmpty()) {
            bubble.text = bubbleTexts[0]
        }
        bubble.alpha = 1f
        bubble.translationY = 0f
        bubbleIndexAt = if (bubbleTexts.isEmpty()) 0 else 0
        bubbleTargetIndex = bubbleIndexAt
        bubbleTransitionMs = -1L
        bubbleSwapDone = false
        startedAtMs = 0L
    }

    private fun renderFrame(elapsedMs: Long) {
        mascot.render(elapsedMs, reducedMotion)

        val alpha = OnboardingMotionState.contentAlpha(elapsedMs, reducedMotion)
        val bubbleAlpha = OnboardingMotionState.bubbleIntroAlpha(elapsedMs, reducedMotion)
        title.alpha = alpha
        subtitle.alpha = alpha
        primary.alpha = alpha
        // Buttons stay clickable/enabled from the first frame regardless of alpha.
        primary.isEnabled = true
        subtitle.isEnabled = true
        title.isEnabled = true

        val index = OnboardingMotionState.bubbleIndexAt(elapsedMs, bubbleTexts.size, reducedMotion)
        if (index != bubbleIndexAt && bubbleTransitionMs < 0L) {
            // A new index appears and no swap is running: start the crossfade/slide.
            bubbleTransitionMs = elapsedMs
            bubbleTargetIndex = index
            bubbleSwapDone = false
        }

        if (bubbleTransitionMs >= 0L) {
            val t = (elapsedMs - bubbleTransitionMs).toFloat() / BUBBLE_FADE_MS
            if (t < 0.5f) {
                // First half: fade/slide out the old text.
                val out = (1f - (t / 0.5f).coerceIn(0f, 1f))
                bubble.alpha = out * bubbleAlpha
                bubble.translationY = OnboardingMotionState.BUBBLE_SLIDE_DP * out * density()
            } else if (t < 1f) {
                // Second half: fade/slide in the new text, swapped at the midpoint.
                if (!bubbleSwapDone) {
                    bubble.text = bubbleTexts.getOrNull(bubbleTargetIndex) ?: bubble.text
                    bubbleSwapDone = true
                }
                val inT = ((t - 0.5f) / 0.5f).coerceIn(0f, 1f)
                bubble.alpha = inT * bubbleAlpha
                bubble.translationY = OnboardingMotionState.BUBBLE_SLIDE_DP * (1f - inT) * density()
            } else {
                // Completed: snap to the target, fully visible and settled.
                bubble.text = bubbleTexts.getOrNull(bubbleTargetIndex) ?: bubble.text
                bubble.alpha = 1f
                bubble.translationY = 0f
                bubbleIndexAt = bubbleTargetIndex
                bubbleTransitionMs = -1L
                bubbleSwapDone = false
            }
        } else if (!bubbleSwapDone) {
            // Settled on the current text: no slide.
            bubble.alpha = bubbleAlpha
            bubble.translationY = 0f
        }
    }

    /** Display density for converting the dp slide to pixels. */
    private fun density(): Float = bubble.resources.displayMetrics.density
}