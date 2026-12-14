package com.amnabd.nabdphone.motion

import android.content.Context
import android.provider.Settings
import android.view.Choreographer
import android.view.View
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Immutable spring preset (D3 Motion Pro model, mass = 1).
 * Android damping ratio: zeta = damping / (2 * sqrt(stiffness)).
 */
data class SpringPreset(
    val stiffness: Double,
    val damping: Double,
    val mass: Double = 1.0
)

object MotionPresets {
    /** zeta ≈ 0.83 — pointer/drag tracking */
    val follow = SpringPreset(900.0, 50.0)
    /** zeta ≈ 0.66 — landing on a value, one subtle overshoot */
    val settle = SpringPreset(280.0, 22.0)
    /** zeta ≈ 0.74 — large surfaces, layout morphs */
    val soft = SpringPreset(260.0, 24.0)
    /** zeta ≈ 0.72 — leading edge of a stretch */
    val lead = SpringPreset(620.0, 36.0)
    /** zeta ≈ 0.69 — trailing edge of a stretch */
    val trail = SpringPreset(190.0, 19.0)
    /** zeta ≈ 0.35 — icon/badge pop on selection */
    val pop = SpringPreset(520.0, 16.0)
    /** zeta ≈ 0.78 — crossfades */
    val fade = SpringPreset(420.0, 32.0)
}

/**
 * Pure semi-implicit Euler spring with 120 Hz sub-stepping.
 * No Android imports are used at runtime, so this runs directly on the JVM.
 */
class SpringValue(
    initial: Double,
    preset: SpringPreset = MotionPresets.settle
) {
    var value: Double = initial
        private set
    var velocity: Double = 0.0
        private set
    var target: Double = initial
        private set

    private var activePreset: SpringPreset = preset.copy()

    fun setTarget(newTarget: Double, overridePreset: SpringPreset? = null) {
        target = newTarget
        if (overridePreset != null) {
            activePreset = overridePreset.copy()
        }
    }

    fun snap(to: Double = target) {
        value = to
        target = to
        velocity = 0.0
    }

    fun isSettled(eps: Double = 0.001): Boolean =
        abs(value - target) <= eps && abs(velocity) <= eps

    fun step(dtSeconds: Double) {
        if (dtSeconds <= 0.0 || isSettled()) return
        val maxSubStep = 1.0 / 120.0
        val steps = ceil(dtSeconds / maxSubStep).toInt().coerceAtLeast(1)
        val h = dtSeconds / steps
        val k = activePreset.stiffness
        val c = activePreset.damping
        val m = activePreset.mass
        for (i in 0 until steps) {
            val force = -k * (value - target) - c * velocity
            val accel = force / m
            velocity += accel * h
            value += velocity * h
        }
    }
}

/**
 * Derived status for the top status island.
 * Priority when several hold: approval pending > paused > accessibility off > bridge state.
 */
enum class StatusPillState {
    APPROVAL_PENDING,
    PAUSED,
    ACCESSIBILITY_OFF,
    BRIDGE_RUNNING,
    BRIDGE_STOPPED
}

fun statusPillState(
    accessibilityEnabled: Boolean,
    bridgeRunning: Boolean,
    paused: Boolean,
    approvalPending: Boolean
): StatusPillState = when {
    approvalPending -> StatusPillState.APPROVAL_PENDING
    paused -> StatusPillState.PAUSED
    !accessibilityEnabled -> StatusPillState.ACCESSIBILITY_OFF
    bridgeRunning -> StatusPillState.BRIDGE_RUNNING
    else -> StatusPillState.BRIDGE_STOPPED
}

/**
 * Frame-driven spring animator backed by Choreographer.
 * Cancelling snaps all springs to their targets and invokes [onUpdate] so no view is left mid-state.
 */
class SpringAnimator(
    private val springs: List<SpringValue>,
    private val onUpdate: () -> Unit,
    private val onEnd: (() -> Unit)? = null,
    private val onCancel: (() -> Unit)? = null
) {
    constructor(
        spring: SpringValue,
        onUpdate: () -> Unit,
        onEnd: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null
    ) : this(listOf(spring), onUpdate, onEnd, onCancel)

    private var running = false
    val isRunning: Boolean get() = running
    private var lastFrameNs = 0L

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val dtSec = if (lastFrameNs == 0L) {
                1.0 / 60.0
            } else {
                ((frameTimeNanos - lastFrameNs).coerceIn(1_000_000L, 50_000_000L)) / 1_000_000_000.0
            }
            lastFrameNs = frameTimeNanos
            for (s in springs) s.step(dtSec)
            onUpdate()
            if (springs.all { it.isSettled() }) {
                for (s in springs) s.snap()
                onUpdate()
                running = false
                onEnd?.invoke()
            } else {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    fun start() {
        if (springs.all { it.isSettled() }) {
            for (s in springs) s.snap()
            onUpdate()
            onEnd?.invoke()
            return
        }
        if (running) return
        running = true
        lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    fun cancel() {
        val wasRunning = running
        if (running) {
            running = false
            Choreographer.getInstance().removeFrameCallback(frameCallback)
        }
        for (s in springs) s.snap()
        onUpdate()
        if (wasRunning) onCancel?.invoke()
    }
}

object Motion {
    /** Single reduced-motion gate checked by every recipe. */
    fun reducedMotion(context: Context): Boolean = try {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) <= 0f
    } catch (_: Exception) {
        false
    }

    /** Crossfades alpha of [view] using [SpringAnimator] (or snaps immediately on reduced motion). */
    fun crossfadeText(
        view: android.widget.TextView,
        newText: CharSequence,
        reduced: Boolean,
        register: (SpringAnimator) -> Unit
    ) {
        if (view.text?.toString() == newText.toString()) return
        if (reduced) {
            view.text = newText
            view.alpha = 1f
            return
        }
        view.animate().cancel()
        val fadeOut = SpringValue(view.alpha.toDouble(), MotionPresets.fade).apply { setTarget(0.0) }
        val snapFinal = {
            view.text = newText
            view.alpha = 1f
        }
        val outAnim = SpringAnimator(
            fadeOut,
            onUpdate = { view.alpha = fadeOut.value.toFloat().coerceIn(0f, 1f) },
            onEnd = {
                view.text = newText
                val fadeIn = SpringValue(0.0, MotionPresets.fade).apply { setTarget(1.0) }
                val inAnim = SpringAnimator(
                    fadeIn,
                    onUpdate = { view.alpha = fadeIn.value.toFloat().coerceIn(0f, 1f) },
                    onCancel = snapFinal
                )
                register(inAnim)
                inAnim.start()
            },
            onCancel = snapFinal
        )
        register(outAnim)
        outAnim.start()
    }

    /** Applies subtle press scale (0.98 on down, pop back on up) without consuming the click. */
    fun attachPressFeedback(view: View, reducedMotionProvider: () -> Boolean, register: (SpringAnimator) -> Unit) {
        val scale = SpringValue(1.0, MotionPresets.pop)
        val anim = SpringAnimator(scale, onUpdate = {
            val v = scale.value.toFloat().coerceIn(0.9f, 1.1f)
            view.scaleX = v
            view.scaleY = v
        })
        register(anim)
        view.setOnTouchListener { _, event ->
            if (reducedMotionProvider()) return@setOnTouchListener false
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    scale.setTarget(0.98, MotionPresets.follow)
                    anim.start()
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    scale.setTarget(1.0, MotionPresets.pop)
                    anim.start()
                }
            }
            false
        }
    }
}
