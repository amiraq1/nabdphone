package com.amnabd.nabdphone.motion

import android.animation.ArgbEvaluator
import android.os.Build
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import com.amnabd.nabdphone.R
import com.google.android.material.button.MaterialButton

sealed interface HoldState {
    object Idle : HoldState
    data class Holding(val progress: Float) : HoldState
    object Completed : HoldState
    object Cancelled : HoldState
}

/** Pure bounds check for ACTION_MOVE cancellation when the finger leaves the button. */
fun isInsideBounds(x: Float, y: Float, width: Int, height: Int): Boolean =
    x >= 0f && x <= width.toFloat() && y >= 0f && y <= height.toFloat()

/**
 * Pure state machine for hold-to-confirm (time injected, unit-testable on JVM).
 * Completion fires at most once per hold.
 */
class HoldToConfirmStateMachine(private val durationMs: Long = 1000L) {
    var state: HoldState = HoldState.Idle
        private set

    private var startMs: Long = 0L
    private var firedCompletion = false

    fun onPress(nowMs: Long): HoldState {
        startMs = nowMs
        firedCompletion = false
        state = HoldState.Holding(0f)
        return state
    }

    fun onTick(nowMs: Long): HoldState {
        if (state !is HoldState.Holding) return state
        val elapsed = (nowMs - startMs).coerceAtLeast(0L)
        val progress = (elapsed.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        return if (progress >= 1f) {
            state = HoldState.Completed
            state
        } else {
            state = HoldState.Holding(progress)
            state
        }
    }

    /** Returns true at most once per completed hold. */
    fun consumeCompletion(): Boolean {
        if (state != HoldState.Completed || firedCompletion) return false
        firedCompletion = true
        return true
    }

    fun onRelease(): HoldState {
        if (state is HoldState.Holding) {
            state = HoldState.Cancelled
        }
        return state
    }

    fun reset(): HoldState {
        firedCompletion = false
        state = HoldState.Idle
        return state
    }
}

/**
 * Wires hold-to-confirm onto [button] and [progressBar] while keeping TalkBack / switch access
 * functional via an accessibility action and click fallback that opens [onAccessibleConfirm].
 */
class HoldToConfirmHelper(
    private val button: MaterialButton,
    private val progressBar: View,
    private val reducedMotion: () -> Boolean,
    private val registerAnimator: (SpringAnimator) -> Unit,
    private val onConfirm: () -> Unit,
    private val onAccessibleConfirm: () -> Unit
) {
    private val machine = HoldToConfirmStateMachine(1000L)
    private val argb = ArgbEvaluator()
    private val amber = ContextCompat.getColor(button.context, R.color.accent)
    private val danger = ContextCompat.getColor(button.context, R.color.danger)

    private var ticking = false
    private val progressSpring = SpringValue(0.0, MotionPresets.settle)
    private val springAnim = SpringAnimator(progressSpring, onUpdate = {
        renderProgress(progressSpring.value.toFloat().coerceIn(0f, 1f))
    })

    private val tickCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!ticking) return
            val s = machine.onTick(System.currentTimeMillis())
            when (s) {
                is HoldState.Holding -> {
                    renderProgress(s.progress)
                    Choreographer.getInstance().postFrameCallback(this)
                }
                is HoldState.Completed -> {
                    ticking = false
                    renderProgress(1f)
                    if (machine.consumeCompletion()) {
                        val haptics = if (Build.VERSION.SDK_INT >= 30) {
                            HapticFeedbackConstants.CONFIRM
                        } else {
                            HapticFeedbackConstants.LONG_PRESS
                        }
                        button.performHapticFeedback(haptics)
                        onConfirm()
                    }
                    resetVisual()
                }
                else -> ticking = false
            }
        }
    }

    init {
        registerAnimator(springAnim)
        progressBar.pivotX = if (button.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            progressBar.width.toFloat()
        } else {
            0f
        }
        renderProgress(0f)

        ViewCompat.addAccessibilityAction(
            button,
            button.context.getString(R.string.revoke_all_a11y_action)
        ) { _, _ ->
            onAccessibleConfirm()
            true
        }

        button.setOnClickListener {
            val am = button.context.getSystemService(AccessibilityManager::class.java)
            if (am != null && am.isTouchExplorationEnabled) {
                onAccessibleConfirm()
            }
        }

        button.setOnTouchListener { v, event ->
            val am = v.context.getSystemService(AccessibilityManager::class.java)
            if (am != null && am.isTouchExplorationEnabled) {
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Keep the surrounding ScrollView from stealing the gesture on a slight finger drift:
                    // a hold is cancelled by lifting, leaving the button bounds, or pausing — not by jitter.
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    springAnim.cancel()
                    machine.onPress(System.currentTimeMillis())
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    ticking = true
                    Choreographer.getInstance().postFrameCallback(tickCallback)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (ticking && !isInsideBounds(event.x, event.y, v.width, v.height)) {
                        cancelHold()
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    cancelHold()
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    true
                }
                else -> false
            }
        }
    }

    private fun cancelHold() {
        if (ticking) {
            ticking = false
            Choreographer.getInstance().removeFrameCallback(tickCallback)
        }
        val current = when (val st = machine.state) {
            is HoldState.Holding -> st.progress
            is HoldState.Completed -> 1f
            else -> 0f
        }
        if (machine.onRelease() == HoldState.Cancelled) {
            if (reducedMotion()) {
                progressSpring.snap(0.0)
                renderProgress(0f)
            } else {
                progressSpring.snap(current.toDouble())
                progressSpring.setTarget(0.0, MotionPresets.settle)
                springAnim.start()
            }
        }
    }

    fun cancel() {
        ticking = false
        Choreographer.getInstance().removeFrameCallback(tickCallback)
        machine.reset()
        springAnim.cancel()
        renderProgress(0f)
        button.parent?.requestDisallowInterceptTouchEvent(false)
    }

    private fun resetVisual() {
        machine.reset()
        progressSpring.snap(0.0)
        renderProgress(0f)
        button.parent?.requestDisallowInterceptTouchEvent(false)
    }

    private fun renderProgress(progress: Float) {
        if (progress <= 0.001f) {
            progressBar.visibility = View.INVISIBLE
            progressBar.scaleX = 0f
            return
        }
        progressBar.visibility = View.VISIBLE
        progressBar.pivotX = if (progressBar.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            progressBar.width.toFloat()
        } else {
            0f
        }
        progressBar.scaleX = progress
        // Amber -> Red in the last 200 ms (progress 0.8..1.0)
        val color = if (progress < 0.8f) {
            amber
        } else {
            val t = ((progress - 0.8f) / 0.2f).coerceIn(0f, 1f)
            argb.evaluate(t, amber, danger) as Int
        }
        progressBar.setBackgroundColor(color)
    }
}
