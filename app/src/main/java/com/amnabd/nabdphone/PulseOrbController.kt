package com.amnabd.nabdphone

import android.accessibilityservice.AccessibilityService
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.amnabd.nabdphone.motion.Motion
import com.amnabd.nabdphone.motion.MotionPresets
import com.amnabd.nabdphone.motion.SpringAnimator
import com.amnabd.nabdphone.motion.SpringValue
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal class PulseOrbView(context: Context) : View(context) {
    var animation: OrbAnimation = OrbAnimation.WAIT
    var reducedMotion: Boolean = false
    var direction: ScrollDirection? = null
    var phaseMs: Float = 0f
    var armPress: Float = 0f
    var pulseScale: Float = 1f
    var rtl: Boolean = false

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x66FFFFFF.toInt()
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x55FFFFFF.toInt()
    }
    private val armPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0xFF234033.toInt()
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x332F4F3F
    }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = AMBER
    }
    private val heartbeatGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = AMBER_LIGHT
    }
    private val heartbeatPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = AMBER_LIGHT
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = AMBER
    }
    private val clipPath = Path()
    private val heartbeatPath = Path()
    private val arcSourcePath = Path()
    private val arcSegmentPath = Path()
    private val arcMeasure = PathMeasure()
    private val rect = RectF()
    private var bodyCenterX = 0f
    private var bodyCenterY = 0f
    private var bodyRadius = 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val size = min(w, h).toFloat().coerceAtLeast(1f)
        bodyRadius = size * 0.275f
        bodyCenterX = w / 2f
        bodyCenterY = h / 2f
        bodyPaint.shader = RadialGradient(
            bodyCenterX - bodyRadius * 0.35f,
            bodyCenterY - bodyRadius * 0.38f,
            bodyRadius * 1.55f,
            intArrayOf(ORB_LIGHT, ORB_MID, ORB_DEEP),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        rimPaint.strokeWidth = size * 0.012f
        armPaint.strokeWidth = size * 0.075f
        ripplePaint.strokeWidth = size * 0.035f
        heartbeatPaint.strokeWidth = size * 0.035f
        heartbeatGlowPaint.strokeWidth = size * 0.07f
        arcPaint.strokeWidth = size * 0.03f
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (bodyRadius <= 0f) onSizeChanged(width, height, 0, 0)
        val size = min(w, h)
        if (size <= 0f || bodyRadius <= 0f) return
        val animated = !reducedMotion
        var scale = if (animated) pulseScale.coerceIn(0.75f, 1.25f) else 1f
        if (animated && animation == OrbAnimation.WAIT) {
            scale *= 1f + sin(phaseMs / 650f * TWO_PI).toFloat() * 0.02f
        }
        val cx = bodyCenterX
        val cy = bodyCenterY
        canvas.save()
        canvas.scale(scale, scale, cx, cy)

        canvas.drawOval(
            rect.apply { set(cx - bodyRadius * 0.85f, bodyCenterY + bodyRadius * 0.95f, cx + bodyRadius * 0.85f, bodyCenterY + bodyRadius * 1.16f) },
            shadowPaint
        )
        if (animated) {
            when (animation) {
                OrbAnimation.TAP -> {
                    val p = ((phaseMs % 700f) / 700f).coerceIn(0f, 1f)
                    drawRipple(canvas, cx, cy, bodyRadius * (1.0f + p * 0.65f), (1f - p) * 0.75f)
                }
                OrbAnimation.OPEN_APP -> {
                    for (i in 0 until 2) {
                        val p = ((phaseMs + i * 325f) % 650f) / 650f
                        drawRipple(canvas, cx, cy, bodyRadius * (1.0f + p * 0.6f), (1f - p) * 0.6f)
                    }
                }
                else -> {}
            }
        }
        drawArms(canvas, cx, cy, size, animated)
        canvas.drawCircle(cx, cy, bodyRadius, bodyPaint)
        canvas.drawCircle(cx, cy, bodyRadius, rimPaint)
        canvas.drawOval(
            rect.apply { set(cx - bodyRadius * 0.55f, cy - bodyRadius * 0.74f, cx - bodyRadius * 0.02f, cy - bodyRadius * 0.22f) },
            highlightPaint
        )
        drawHeartbeat(canvas, cx, cy, animated)
        if (animated && animation == OrbAnimation.SCROLL) drawScrollArc(canvas, cx, cy)
        canvas.restore()
    }

    private fun drawRipple(canvas: Canvas, cx: Float, cy: Float, radius: Float, alpha: Float) {
        ripplePaint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, radius, ripplePaint)
    }

    private fun drawArms(canvas: Canvas, cx: Float, cy: Float, size: Float, animated: Boolean) {
        var leftDx = 0f
        var leftDy = 0f
        var rightDx = 0f
        var rightDy = 0f
        if (animated) {
            when (animation) {
                OrbAnimation.TYPE -> {
                    val p = phaseMs / 110f * TWO_PI
                    leftDy = sin(p).toFloat() * size * 0.04f
                    rightDy = sin(p + PI.toFloat()).toFloat() * size * 0.04f
                }
                OrbAnimation.TAP -> {
                    val press = armPress.coerceIn(0f, 1.2f)
                    rightDy = press * size * 0.09f
                    rightDx = press * size * 0.025f
                }
                OrbAnimation.SCROLL -> {
                    val p = ((phaseMs % 600f) / 600f).coerceIn(0f, 1f)
                    val travel = sin(p * PI.toFloat()).toFloat() * size * 0.11f
                    when (direction ?: ScrollDirection.DOWN) {
                        ScrollDirection.DOWN -> { leftDy = -travel; rightDy = -travel }
                        ScrollDirection.UP -> { leftDy = travel; rightDy = travel }
                        ScrollDirection.RIGHT -> { leftDx = travel; rightDx = travel }
                        ScrollDirection.LEFT -> { leftDx = -travel; rightDx = -travel }
                    }
                }
                else -> {}
            }
        }
        val armLen = bodyRadius * 0.55f
        val shoulderLeftX = cx - bodyRadius * 0.92f
        val shoulderRightX = cx + bodyRadius * 0.92f
        val handLeftX = shoulderLeftX - armLen * 0.65f + leftDx
        val handLeftY = cy + armLen * 0.16f + leftDy
        val handRightX = shoulderRightX + armLen * 0.65f + rightDx
        val handRightY = cy + armLen * 0.16f + rightDy
        canvas.drawLine(shoulderLeftX, cy, handLeftX, handLeftY, armPaint)
        canvas.drawLine(shoulderRightX, cy, handRightX, handRightY, armPaint)
        val handRadius = armPaint.strokeWidth * 0.62f
        canvas.drawCircle(handLeftX, handLeftY, handRadius, armPaint)
        canvas.drawCircle(handRightX, handRightY, handRadius, armPaint)
    }

    private fun drawHeartbeat(canvas: Canvas, cx: Float, cy: Float, animated: Boolean) {
        val baseY = cy + bodyRadius * 0.12f
        val pulseW = bodyRadius * 0.68f
        val travel = if (animated) ((phaseMs % 1100f) / 1100f).coerceIn(0f, 1f) else 0.5f
        val leftEdge = cx - bodyRadius * 0.88f
        val span = bodyRadius * 1.76f
        val progress = if (rtl) 1f - travel else travel
        val x0 = leftEdge + span * progress - pulseW * 0.5f
        heartbeatPath.reset()
        heartbeatPath.moveTo(x0, baseY)
        heartbeatPath.lineTo(x0 + pulseW * 0.18f, baseY)
        heartbeatPath.lineTo(x0 + pulseW * 0.30f, baseY - bodyRadius * 0.22f)
        heartbeatPath.lineTo(x0 + pulseW * 0.42f, baseY + bodyRadius * 0.28f)
        heartbeatPath.lineTo(x0 + pulseW * 0.55f, baseY - bodyRadius * 0.38f)
        heartbeatPath.lineTo(x0 + pulseW * 0.68f, baseY + bodyRadius * 0.12f)
        heartbeatPath.lineTo(x0 + pulseW * 0.80f, baseY)
        heartbeatPath.lineTo(x0 + pulseW, baseY)
        canvas.save()
        clipPath.reset()
        clipPath.addCircle(cx, cy, bodyRadius, Path.Direction.CW)
        canvas.clipPath(clipPath)
        heartbeatGlowPaint.alpha = 70
        canvas.drawPath(heartbeatPath, heartbeatGlowPaint)
        heartbeatPaint.alpha = 255
        canvas.drawPath(heartbeatPath, heartbeatPaint)
        canvas.restore()
    }

    private fun drawScrollArc(canvas: Canvas, cx: Float, cy: Float) {
        val reach = bodyRadius * 1.28f
        val dx = bodyRadius * 0.6f
        arcSourcePath.reset()
        when (direction ?: ScrollDirection.DOWN) {
            ScrollDirection.DOWN -> {
                arcSourcePath.moveTo(cx + reach, cy - dx)
                arcSourcePath.quadTo(cx + reach + bodyRadius * 0.22f, cy, cx + reach, cy + dx)
            }
            ScrollDirection.UP -> {
                arcSourcePath.moveTo(cx - reach, cy + dx)
                arcSourcePath.quadTo(cx - reach - bodyRadius * 0.22f, cy, cx - reach, cy - dx)
            }
            ScrollDirection.RIGHT -> {
                arcSourcePath.moveTo(cx - dx, cy - reach)
                arcSourcePath.quadTo(cx, cy - reach - bodyRadius * 0.22f, cx + dx, cy - reach)
            }
            ScrollDirection.LEFT -> {
                arcSourcePath.moveTo(cx + dx, cy + reach)
                arcSourcePath.quadTo(cx, cy + reach + bodyRadius * 0.22f, cx - dx, cy + reach)
            }
        }
        val p = ((phaseMs % 600f) / 600f).coerceIn(0f, 1f)
        arcMeasure.setPath(arcSourcePath, false)
        val len = arcMeasure.length
        if (len <= 0f) return
        val segLen = len * 0.35f
        val start = (p * (len - segLen)).coerceIn(0f, (len - segLen).coerceAtLeast(0f))
        arcSegmentPath.reset()
        arcMeasure.getSegment(start, (start + segLen).coerceAtMost(len), arcSegmentPath, true)
        arcPaint.alpha = ((1f - abs(p - 0.5f) * 1.2f) * 220f).toInt().coerceIn(40, 220)
        canvas.drawPath(arcSegmentPath, arcPaint)
    }

    private companion object {
        val TWO_PI = (PI * 2.0).toFloat()
        val AMBER = 0xFFC88A2B.toInt()
        val AMBER_LIGHT = 0xFFFFC66B.toInt()
        val ORB_LIGHT = 0xFFFFE6B8.toInt()
        val ORB_MID = 0xFF4E7A63.toInt()
        val ORB_DEEP = 0xFF234033.toInt()
    }
}

/**
 * Canvas-drawn pulse orb overlay. Every entry point is fire-and-forget on the main looper and
 * swallowed on failure, so a broken animation can never delay, reorder or block a control action.
 */
internal class PulseOrbController(
    private val service: AccessibilityService,
    private val foregroundPackage: () -> String?
) : PulseOrbSink {
    private companion object {
        const val TAG = "PulseOrb"
        const val BASE_ACTION_MS = 650L
        const val OPEN_APP_MS = 750L
        const val WAIT_TAIL_MS = 250L
        const val TOP_MARGIN_DP = 4f
        const val MIN_DISPLAY_MS = 150L
        const val IDLE_TICK_MS = 500L
    }

    private val main = Handler(Looper.getMainLooper())
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: PulseOrbView? = null
    private var params: WindowManager.LayoutParams? = null
    private var fadeAnim: SpringAnimator? = null
    private var returnToIdle: Runnable? = null
    private var state = OrbState()
    private var tickerRunning = false
    private var idleTickerRunning = false
    private var lastIdleTickMs = 0L
    private var actionActive = false
    private var lastFrameNs = 0L
    private var phaseMs = 0.0
    private var generation = 0
    @Volatile
    private var destroyed = false
    private val armPress = SpringValue(0.0, MotionPresets.follow)
    private val pulseScale = SpringValue(1.0, MotionPresets.pop)

    private val configCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            try {
                main.post {
                    try {
                        if (!destroyed) repositionAtAnchor()
                    } catch (_: Exception) {
                        failAndHide()
                    }
                }
            } catch (_: Exception) {
                // Animation is best effort; configuration changes never affect control actions.
            }
        }

        override fun onLowMemory() {}
    }

    init {
        try {
            service.registerComponentCallbacks(configCallbacks)
        } catch (_: Exception) {
            // ignore: the orb still positions itself on every trigger
        }
    }

    @Volatile
    var showing = false
        private set

    override fun onTap(x: Int, y: Int) {
        trigger("phone_click", null, -1L)
    }

    override fun onType(x: Int, y: Int) {
        trigger("phone_type", null, -1L)
    }

    override fun onScroll(direction: ScrollDirection, x: Int?, y: Int?) {
        trigger("phone_scroll", direction, -1L)
    }

    override fun onOpenApp() {
        trigger("phone_open_app", null, -1L)
    }

    override fun onWait(ms: Long) {
        trigger("phone_wait", null, ms)
    }

    private fun trigger(tool: String, direction: ScrollDirection?, waitMs: Long) {
        if (destroyed) return
        try {
            main.post {
                try {
                    if (!destroyed) onTriggerMain(tool, direction, waitMs)
                } catch (_: Exception) {
                    failAndHide()
                }
            }
        } catch (_: Exception) {
            // Animation is best effort; the control action continues regardless.
        }
    }

    /**
     * Persistent visibility entry point. Shows the idle orb when every visibility condition holds,
     * hides it with the mapped reason when any fails, and respects revoke suppression unless
     * [clearRevoke] is set (a relevant preference change).
     */
    fun showIfSafe(foregroundPkg: String? = null, clearRevoke: Boolean = false) {
        try {
            if (destroyed) return
            if (Looper.myLooper() == Looper.getMainLooper()) {
                refreshMain(foregroundPkg, clearRevoke)
            } else {
                main.post {
                    try {
                        if (!destroyed) refreshMain(foregroundPkg, clearRevoke)
                    } catch (_: Throwable) {
                        // ignore
                    }
                }
            }
        } catch (_: Throwable) {
            // ignore
        }
    }

    private fun refreshMain(foregroundPkg: String?, clearRevoke: Boolean) {
        if (destroyed) return
        val scale = currentAnimatorScale()
        val reduced = PulseOrbStateMachine.reducedMotionFor(scale) || safeReducedMotion()
        val conditions = currentConditions().copy(foregroundPackage = foregroundPkg ?: safeForeground())
        val next = PulseOrbStateMachine.reduce(
            state,
            OrbEvent.ShowIfSafe(conditions, clearRevoke = clearRevoke, reducedMotion = reduced)
        )
        if (!next.visible) {
            if (showing || view != null) {
                val reason = PulseOrbStateMachine.hideReason(conditions)
                    ?: next.hideReason
                    ?: OrbHideReason.POLICY_REFUSAL
                teardown(reason)
            } else {
                state = next
            }
            return
        }
        if (showing && view != null) {
            state = next
            if (!actionActive) {
                val v = view
                if (v != null) {
                    if (reduced) {
                        state = state.copy(reducedMotion = true)
                        stopTicker()
                        stopIdleTicker()
                        v.animation = OrbAnimation.WAIT
                        v.reducedMotion = true
                        v.invalidate()
                    } else if (!idleTickerRunning) {
                        if (state.reducedMotion) state = state.copy(reducedMotion = false)
                        v.animation = OrbAnimation.WAIT
                        v.reducedMotion = false
                        startIdleTicker()
                    }
                }
            }
            return
        }
        state = next
        actionActive = false
        val (sw, sh) = displaySize()
        val density = displayDensity()
        val size = PulseOrbStateMachine.orbSizePx(density, sw, sh)
        val anchor = PulseOrbStateMachine.anchorCenter(sw, sh, size, TOP_MARGIN_DP * density)
        val rtl = service.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val v = ensureView(size, rtl)
        if (v == null) {
            failAndHide()
            return
        }
        val wasShowing = showing
        fadeAnim?.let { safeCancel(it) }
        fadeAnim = null
        cancelReturnToIdle()
        stopTicker()
        stopIdleTicker()
        v.animation = OrbAnimation.WAIT
        v.reducedMotion = reduced
        v.direction = null
        v.rtl = rtl
        v.phaseMs = 0f
        v.armPress = 0f
        v.pulseScale = 1f
        v.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        phaseMs = 0.0
        positionView(anchor.x, anchor.y, size, sw, rtl)
        if (reduced) {
            v.alpha = 1f
            v.reducedMotion = true
            showing = true
            v.invalidate()
        } else {
            if (!wasShowing) v.alpha = 0f
            val alpha = SpringValue(if (wasShowing) v.alpha.toDouble() else 0.0, MotionPresets.fade).apply { setTarget(1.0) }
            val anim = SpringAnimator(
                alpha,
                onUpdate = {
                    try {
                        v.alpha = alpha.value.toFloat().coerceIn(0f, 1f)
                    } catch (_: Exception) {
                        failAndHide()
                    }
                }
            )
            fadeAnim = anim
            try {
                anim.start()
            } catch (_: Exception) {
                failAndHide()
                return
            }
            showing = true
            startIdleTicker()
        }
    }

    private fun onTriggerMain(tool: String, direction: ScrollDirection?, waitMs: Long) {
        // The next control action lifts revoke suppression even if the action is later refused.
        state = state.copy(revoked = false)
        val reason = PulseOrbStateMachine.hideReason(currentConditions())
        if (reason != null) {
            teardown(reason)
            return
        }
        actionActive = true
        val scale = currentAnimatorScale()
        val reduced = PulseOrbStateMachine.reducedMotionFor(scale) || safeReducedMotion()
        val animation = PulseOrbStateMachine.animationFor(tool)
        val (sw, sh) = displaySize()
        val density = displayDensity()
        val size = PulseOrbStateMachine.orbSizePx(density, sw, sh)
        val anchor = PulseOrbStateMachine.anchorCenter(sw, sh, size, TOP_MARGIN_DP * density)
        val rtl = service.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        state = PulseOrbStateMachine.start(animation, reduced, direction)
        generation++
        val v = ensureView(size, rtl)
        if (v == null) {
            failAndHide()
            return
        }
        val wasShowing = showing

        fadeAnim?.let { safeCancel(it) }
        fadeAnim = null
        cancelReturnToIdle()
        stopTicker()
        stopIdleTicker()

        v.animation = animation
        v.reducedMotion = reduced
        v.direction = direction
        v.rtl = rtl
        v.phaseMs = 0f
        v.armPress = 0f
        v.pulseScale = 1f
        v.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        phaseMs = 0.0
        positionView(anchor.x, anchor.y, size, sw, rtl)

        if (reduced) {
            v.alpha = 1f
            v.reducedMotion = true
            v.invalidate()
        } else {
            if (!wasShowing) v.alpha = 0f
            val alpha = SpringValue(if (wasShowing) v.alpha.toDouble() else 0.0, MotionPresets.fade).apply { setTarget(1.0) }
            val anim = SpringAnimator(
                alpha,
                onUpdate = {
                    try {
                        v.alpha = alpha.value.toFloat().coerceIn(0f, 1f)
                    } catch (_: Exception) {
                        failAndHide()
                    }
                }
            )
            fadeAnim = anim
            try {
                anim.start()
            } catch (_: Exception) {
                failAndHide()
                return
            }
            armPress.snap(0.0)
            pulseScale.snap(1.0)
            when (animation) {
                OrbAnimation.TAP -> {
                    armPress.setTarget(1.0, MotionPresets.follow)
                    val releaseGen = generation
                    val releaseDelay = PulseOrbStateMachine.scaledDurationMs(160L, scale).coerceAtLeast(1L)
                    main.postDelayed({
                        try {
                            if (releaseGen == generation && !state.reducedMotion) {
                                armPress.setTarget(0.0, MotionPresets.settle)
                            }
                        } catch (_: Exception) {
                            failAndHide()
                        }
                    }, releaseDelay)
                }
                OrbAnimation.OPEN_APP -> {
                    pulseScale.snap(0.82)
                    pulseScale.setTarget(1.0, MotionPresets.pop)
                }
                else -> {}
            }
            startTicker()
        }

        showing = true
        val baseMs = when {
            animation == OrbAnimation.WAIT && waitMs > 0L -> waitMs + WAIT_TAIL_MS
            animation == OrbAnimation.OPEN_APP -> OPEN_APP_MS
            else -> BASE_ACTION_MS
        }
        val displayMs = when {
            animation == OrbAnimation.WAIT && waitMs > 0L -> baseMs
            reduced -> baseMs
            else -> PulseOrbStateMachine.scaledDurationMs(baseMs, scale).coerceAtLeast(MIN_DISPLAY_MS)
        }
        scheduleReturnToIdle(displayMs)
    }

    @Suppress("DEPRECATION")
    private fun displaySize(): Pair<Int, Int> = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val point = Point()
            wm.defaultDisplay.getRealSize(point)
            point.x to point.y
        }
    } catch (_: Exception) {
        val dm = service.resources.displayMetrics
        dm.widthPixels to dm.heightPixels
    }

    private fun displayDensity(): Float {
        val density = service.resources.displayMetrics.density
        return if (density > 0f && !density.isNaN()) density else 1f
    }

    private fun repositionAtAnchor() {
        if (destroyed || !showing) return
        val (sw, sh) = displaySize()
        val density = displayDensity()
        val size = PulseOrbStateMachine.orbSizePx(density, sw, sh)
        val rtl = service.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val v = ensureView(size, rtl)
        if (v == null) {
            failAndHide()
            return
        }
        v.rtl = rtl
        v.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        val anchor = PulseOrbStateMachine.anchorCenter(sw, sh, size, TOP_MARGIN_DP * density)
        positionView(anchor.x, anchor.y, size, sw, rtl)
    }

    private fun ensureView(size: Float, rtl: Boolean): PulseOrbView? {
        val existing = view
        val existingParams = params
        if (existing != null && existingParams != null) {
            val px = size.toInt().coerceAtLeast(1)
            if (existingParams.width != px || existingParams.height != px) {
                existingParams.width = px
                existingParams.height = px
                try {
                    wm.updateViewLayout(existing, existingParams)
                } catch (e: Exception) {
                    Log.w(TAG, "updateViewLayout failed: ${e.javaClass.simpleName}")
                    removeViewOnly()
                    return null
                }
            }
            existing.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            return existing
        }
        return try {
            val px = size.toInt().coerceAtLeast(1)
            val v = PulseOrbView(service)
            v.alpha = 0f
            v.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            v.rtl = rtl
            val lp = WindowManager.LayoutParams(
                px,
                px,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
            }
            wm.addView(v, lp)
            view = v
            params = lp
            v
        } catch (e: Exception) {
            Log.w(TAG, "addView failed: ${e.javaClass.simpleName}")
            removeViewOnly()
            null
        }
    }

    private fun positionView(cx: Float, cy: Float, size: Float, screenW: Int, rtl: Boolean) {
        val p = params ?: return
        val v = view ?: return
        val left = cx - size / 2f
        val top = cy - size / 2f
        p.x = PulseOrbStateMachine.layoutOffsetX(left, size, screenW, rtl)
        p.y = top.roundToInt()
        try {
            wm.updateViewLayout(v, p)
        } catch (_: Exception) {
            failAndHide()
        }
    }

    private fun startTicker() {
        if (tickerRunning) return
        tickerRunning = true
        lastFrameNs = 0L
        try {
            Choreographer.getInstance().postFrameCallback(frameCallback)
        } catch (_: Exception) {
            tickerRunning = false
            failAndHide()
        }
    }

    private fun stopTicker() {
        if (!tickerRunning) return
        tickerRunning = false
        try {
            Choreographer.getInstance().removeFrameCallback(frameCallback)
        } catch (_: Exception) {
            // ignore
        }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!tickerRunning) return
            try {
                val v = view
                if (v == null) {
                    tickerRunning = false
                    return
                }
                val scale = currentAnimatorScale()
                if (state.reducedMotion || PulseOrbStateMachine.reducedMotionFor(scale)) {
                    tickerRunning = false
                    v.reducedMotion = true
                    v.invalidate()
                    return
                }
                val dtMs = if (lastFrameNs == 0L) {
                    16.0
                } else {
                    ((frameTimeNanos - lastFrameNs) / 1_000_000.0).coerceIn(1.0, 50.0)
                }
                lastFrameNs = frameTimeNanos
                val visualDt = dtMs / scale
                phaseMs = (phaseMs + visualDt) % 60_000.0
                val dtSeconds = (visualDt / 1000.0).coerceIn(0.0, 0.05)
                armPress.step(dtSeconds)
                pulseScale.step(dtSeconds)
                v.phaseMs = phaseMs.toFloat()
                v.armPress = armPress.value.toFloat().coerceIn(0f, 1.2f)
                v.pulseScale = pulseScale.value.toFloat().coerceIn(0.75f, 1.25f)
                v.invalidate()
                Choreographer.getInstance().postFrameCallback(this)
            } catch (_: Exception) {
                failAndHide()
            }
        }
    }

    private fun startIdleTicker() {
        stopIdleTicker()
        val v = view ?: return
        if (state.reducedMotion || isReducedNow()) {
            state = state.copy(reducedMotion = true)
            v.reducedMotion = true
            v.invalidate()
            return
        }
        v.reducedMotion = false
        idleTickerRunning = true
        lastIdleTickMs = SystemClock.uptimeMillis()
        main.postDelayed(idleTick, IDLE_TICK_MS)
    }

    private fun stopIdleTicker() {
        idleTickerRunning = false
        main.removeCallbacks(idleTick)
    }

    private val idleTick = object : Runnable {
        override fun run() {
            if (!idleTickerRunning) return
            try {
                if (destroyed || !showing || actionActive) {
                    idleTickerRunning = false
                    return
                }
                val v = view
                if (v == null) {
                    idleTickerRunning = false
                    return
                }
                val scale = currentAnimatorScale()
                if (state.reducedMotion || PulseOrbStateMachine.reducedMotionFor(scale) || safeReducedMotion()) {
                    idleTickerRunning = false
                    state = state.copy(reducedMotion = true)
                    v.reducedMotion = true
                    v.invalidate()
                    return
                }
                val now = SystemClock.uptimeMillis()
                val dt = if (lastIdleTickMs == 0L) {
                    IDLE_TICK_MS.toDouble()
                } else {
                    (now - lastIdleTickMs).toDouble().coerceIn(1.0, IDLE_TICK_MS * 4.0)
                }
                lastIdleTickMs = now
                phaseMs = (phaseMs + dt / scale) % 60_000.0
                v.animation = OrbAnimation.WAIT
                v.reducedMotion = false
                v.phaseMs = phaseMs.toFloat()
                v.invalidate()
                main.postDelayed(this, IDLE_TICK_MS)
            } catch (_: Exception) {
                failAndHide()
            }
        }
    }

    private fun scheduleReturnToIdle(delayMs: Long) {
        cancelReturnToIdle()
        val gen = generation
        val r = Runnable {
            try {
                if (gen == generation) returnToIdleMain()
            } catch (_: Exception) {
                failAndHide()
            }
        }
        returnToIdle = r
        main.postDelayed(r, delayMs.coerceAtLeast(1L))
    }

    private fun cancelReturnToIdle() {
        returnToIdle?.let { main.removeCallbacks(it) }
        returnToIdle = null
    }

    private fun returnToIdleMain() {
        if (destroyed) return
        actionActive = false
        val scale = currentAnimatorScale()
        val reduced = PulseOrbStateMachine.reducedMotionFor(scale) || safeReducedMotion()
        val conditions = currentConditions()
        val next = PulseOrbStateMachine.reduce(
            state,
            OrbEvent.ActionFinished(conditions, reducedMotion = reduced)
        )
        if (!next.visible) {
            val reason = PulseOrbStateMachine.hideReason(conditions)
                ?: next.hideReason
                ?: OrbHideReason.POLICY_REFUSAL
            teardown(reason)
            return
        }
        state = next
        val v = view
        if (v == null) {
            showing = false
            refreshMain(conditions.foregroundPackage, clearRevoke = false)
            return
        }
        fadeAnim?.let { safeCancel(it) }
        fadeAnim = null
        stopTicker()
        stopIdleTicker()
        v.animation = OrbAnimation.WAIT
        v.reducedMotion = reduced
        v.direction = null
        v.armPress = 0f
        v.pulseScale = 1f
        v.alpha = 1f
        phaseMs = 0.0
        v.phaseMs = 0f
        showing = true
        v.invalidate()
        if (!reduced) startIdleTicker()
    }

    fun hideImmediately(reason: OrbHideReason) {
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                teardown(reason)
            } else {
                main.post {
                    try {
                        teardown(reason)
                    } catch (_: Throwable) {
                        // ignore
                    }
                }
            }
        } catch (_: Throwable) {
            // ignore
        }
    }

    fun hideIfUnsafe(foregroundPkg: String?, guardTriggered: Boolean = false) {
        if (!showing) return
        val conditions = currentConditions().copy(foregroundPackage = foregroundPkg, guardTriggered = guardTriggered)
        val reason = PulseOrbStateMachine.hideReason(conditions) ?: return
        hideImmediately(reason)
    }

    fun destroy() {
        destroyed = true
        try {
            service.unregisterComponentCallbacks(configCallbacks)
        } catch (_: Exception) {
            // ignore
        }
        hideImmediately(OrbHideReason.DETACH)
    }

    private fun currentConditions(): OrbConditions = OrbConditions(
        paused = Prefs.pauseOn(service),
        controlEnabled = Prefs.controlEnabled(service),
        orbOn = Prefs.pulseOrbOn(service),
        foregroundPackage = safeForeground(),
        extraSensitive = Prefs.extraSensitive(service),
        guardTriggered = false,
        detached = destroyed
    )

    private fun safeForeground(): String? = try {
        foregroundPackage()
    } catch (_: Exception) {
        null
    }

    private fun currentAnimatorScale(): Float = try {
        Settings.Global.getFloat(service.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    } catch (_: Exception) {
        1f
    }

    private fun isReducedNow(): Boolean = try {
        Motion.reducedMotion(service) || PulseOrbStateMachine.reducedMotionFor(currentAnimatorScale())
    } catch (_: Exception) {
        false
    }

    private fun safeReducedMotion(): Boolean = try {
        Motion.reducedMotion(service)
    } catch (_: Exception) {
        false
    }

    private fun safeCancel(anim: SpringAnimator) {
        try {
            anim.cancel()
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun failAndHide() {
        try {
            teardown(OrbHideReason.ANIMATION_FAILED)
        } catch (_: Throwable) {
            removeViewOnly()
            showing = false
        }
    }

    private fun teardown(reason: OrbHideReason) {
        showing = false
        actionActive = false
        state = PulseOrbStateMachine.hide(state, reason)
        generation++
        val fade = fadeAnim
        fadeAnim = null
        cancelReturnToIdle()
        stopTicker()
        stopIdleTicker()
        val v = view
        view = null
        params = null
        if (fade != null) safeCancel(fade)
        if (v != null) {
            try {
                wm.removeView(v)
            } catch (e: Exception) {
                Log.w(TAG, "removeView failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun removeViewOnly() {
        val v = view
        view = null
        params = null
        if (v != null) {
            try {
                wm.removeView(v)
            } catch (_: Exception) {
                // ignore
            }
        }
    }
}
