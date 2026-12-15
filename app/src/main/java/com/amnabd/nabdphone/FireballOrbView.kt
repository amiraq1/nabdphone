package com.amnabd.nabdphone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper
import kotlin.math.abs

/** Touch / accessibility callbacks raised by the capsule. */
internal interface OrbInteractionListener {
    fun onOrbBodyTap()
    fun onOrbBodyLongPress()
    fun onOrbPauseClick()
    fun onOrbApproveClick()
    fun onOrbDenyClick()
}

/**
 * Canvas-drawn fireball character: a warm fireball with eyes, two hands typing on a tiny laptop,
 * living inside a dark capsule (or an amber-bordered approval card). Pure drawing + hit testing;
 * all state comes from [PulseOrbController].
 */
internal class FireballOrbView(context: Context) : View(context) {
    var listener: OrbInteractionListener? = null

    var visualState: OrbVisualState = OrbVisualState.IDLE
        set(value) {
            if (field != value) {
                field = value
                invalidateRects()
                refreshAccessibility()
            }
        }

    var expandedByTap: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidateRects()
                refreshAccessibility()
            }
        }

    var phaseMs: Float = 0f
    var reducedMotion: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }
    var rtl: Boolean = true
    var actionLabel: CharSequence? = null
        set(value) {
            if (field?.toString() != value?.toString()) {
                field = value
                refreshAccessibility()
                invalidate()
            }
        }
    var approvalTitle: CharSequence? = null
        set(value) {
            if (field?.toString() != value?.toString()) {
                field = value
                refreshAccessibility()
                invalidate()
            }
        }
    var approvalDetail: CharSequence? = null
        set(value) {
            if (field?.toString() != value?.toString()) {
                field = value
                refreshAccessibility()
                invalidate()
            }
        }
    var approvalRemainingMs: Long = 0L
    var approvalFraction: Float = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
        }

    private val d = resources.displayMetrics.density.coerceAtLeast(0.5f)
    private fun dp(v: Float): Float = v * d
    private fun rectOf(l: Float, t: Float, r: Float, b: Float): RectF {
        tmpRect.set(l, t, r, b)
        return tmpRect
    }
    private fun sp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    // ---- Paints ----
    private val capsulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = CAPSULE_BG }
    private val capsuleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
        color = CAPSULE_STROKE
    }
    private val approvalStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        color = AMBER
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val emberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val flameOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = ORANGE }
    private val flameInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = AMBER_BRIGHT }
    private val flameCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = GOLD }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = CREAM }
    private val pupilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = CAPSULE_BG }
    private val eyeLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(1.4f)
        color = CREAM
    }
    private val laptopPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = LAPTOP }
    private val laptopBasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = LAPTOP_BASE }
    private val laptopLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = AMBER
        alpha = 210
    }
    private val handPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = HAND }
    private val handStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = AMBER_BRIGHT
    }
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = GOLD }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = TRACK }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = AMBER }
    private val buttonFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = AMBER }
    private val buttonStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        color = CREAM
        alpha = 150
    }
    private val stateTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = CREAM
        textSize = sp(14f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val buttonTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = CAPSULE_BG
        textSize = sp(14f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val denyTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = CREAM
        textSize = sp(14f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val approvalTitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = CREAM
        textSize = sp(15f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val approvalDetailPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MUTED_LIGHT
        textSize = sp(12.5f)
    }

    // ---- Cached shaders (rebuilt only when the character radius changes) ----
    private var shaderRadius = -1f
    private var glowShader: RadialGradient? = null
    private var bodyShader: RadialGradient? = null
    private var emberShader: RadialGradient? = null

    // ---- Layout rects ----
    private val capsuleRect = RectF()
    private val pauseRect = RectF()
    private val approveRect = RectF()
    private val denyRect = RectF()
    private val tmpRect = RectF()
    private val tmpRect2 = RectF()
    private val flamePath = Path()
    private var rectW = -1f
    private var rectH = -1f

    // ---- Touch ----
    private enum class Region { NONE, BODY, PAUSE, APPROVE, DENY }
    private var downX = 0f
    private var downY = 0f
    private var downRegion = Region.NONE
    private var longPressFired = false
    private var pressed = false
    private val longPressRunnable = Runnable {
        if (downRegion == Region.BODY && !longPressFired) {
            longPressFired = true
            pressed = false
            invalidate()
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            listener?.onOrbBodyLongPress()
        }
    }

    private val touchHelper = object : ExploreByTouchHelper(this) {
        override fun getVirtualViewAt(x: Float, y: Float): Int = when (hitTest(x, y)) {
            Region.BODY -> VID_BODY
            Region.PAUSE -> VID_PAUSE
            Region.APPROVE -> VID_APPROVE
            Region.DENY -> VID_DENY
            Region.NONE -> INVALID_ID
        }

        override fun getVisibleVirtualViews(virtualViewIds: MutableList<Int>) {
            if (visualState == OrbVisualState.HIDDEN) return
            virtualViewIds.add(VID_BODY)
            if (shouldShowOrbPauseButton(visualState, expandedByTap)) virtualViewIds.add(VID_PAUSE)
            if (visualState == OrbVisualState.APPROVAL) {
                virtualViewIds.add(VID_APPROVE)
                virtualViewIds.add(VID_DENY)
            }
        }

        override fun onPopulateNodeForVirtualView(virtualViewId: Int, node: AccessibilityNodeInfoCompat) {
            ensureRects()
            node.className = "android.widget.Button"
            node.isFocusable = true
            node.isClickable = true
            node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
            val r = when (virtualViewId) {
                VID_PAUSE -> pauseRect
                VID_APPROVE -> approveRect
                VID_DENY -> denyRect
                else -> capsuleRect
            }
            node.setBoundsInParent(android.graphics.Rect(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt()))
            node.contentDescription = when (virtualViewId) {
                VID_PAUSE -> context.getString(
                    if (visualState == OrbVisualState.PAUSED) R.string.orb_cd_resume_button else R.string.orb_cd_pause_button
                )
                VID_APPROVE -> context.getString(R.string.orb_cd_approve_button)
                VID_DENY -> context.getString(R.string.orb_cd_deny_button)
                else -> bodyContentDescription()
            }
            if (virtualViewId == VID_BODY) {
                node.isLongClickable = true
                node.addAction(AccessibilityNodeInfoCompat.ACTION_LONG_CLICK)
            }
        }

        override fun onPerformActionForVirtualView(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean = when (action) {
            AccessibilityNodeInfoCompat.ACTION_CLICK -> {
                when (virtualViewId) {
                    VID_PAUSE -> listener?.onOrbPauseClick()
                    VID_APPROVE -> listener?.onOrbApproveClick()
                    VID_DENY -> listener?.onOrbDenyClick()
                    else -> listener?.onOrbBodyTap()
                }
                true
            }
            AccessibilityNodeInfoCompat.ACTION_LONG_CLICK -> {
                if (virtualViewId == VID_BODY) {
                    listener?.onOrbBodyLongPress()
                    true
                } else {
                    false
                }
            }
            else -> false
        }
    }

    init {
        ViewCompat.setAccessibilityDelegate(this, touchHelper)
        ViewCompat.setImportantForAccessibility(this, ViewCompat.IMPORTANT_FOR_ACCESSIBILITY_YES)
        isFocusable = true
        isClickable = true
        isLongClickable = true
    }

    /** Re-announces the current state to accessibility services (state/button/countdown changes). */
    fun refreshAccessibility() {
        try {
            touchHelper.invalidateRoot()
        } catch (_: Exception) {
            // best effort
        }
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean =
        try {
            touchHelper.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)
        } catch (_: Exception) {
            super.dispatchHoverEvent(event)
        }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rectW = w.toFloat()
        rectH = h.toFloat()
        invalidateRects()
    }

    private fun ensureRects() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w != rectW || h != rectH || capsuleRect.isEmpty) {
            rectW = w
            rectH = h
            invalidateRects()
        }
    }

    private fun invalidateRects() {
        val w = if (rectW > 0f) rectW else width.toFloat()
        val h = if (rectH > 0f) rectH else height.toFloat()
        if (w <= 0f || h <= 0f) return
        capsuleRect.set(0f, 0f, w, h)
        pauseRect.setEmpty()
        approveRect.setEmpty()
        denyRect.setEmpty()
        if (visualState == OrbVisualState.APPROVAL) {
            val pad = dp(12f)
            val gap = dp(10f)
            val btnH = dp(48f)
            val top = h - pad - btnH
            val bw = ((w - 2f * pad - gap) / 2f).coerceAtLeast(1f)
            if (rtl) {
                approveRect.set(w - pad - bw, top, w - pad, top + btnH)
                denyRect.set(pad, top, pad + bw, top + btnH)
            } else {
                approveRect.set(pad, top, pad + bw, top + btnH)
                denyRect.set(w - pad - bw, top, w - pad, top + btnH)
            }
        } else if (shouldShowOrbPauseButton(visualState, expandedByTap)) {
            val bw = dp(76f)
            val bh = dp(48f)
            val pad = dp(8f)
            val top = (h - bh) / 2f
            if (rtl) pauseRect.set(pad, top, pad + bw, top + bh)
            else pauseRect.set(w - pad - bw, top, w - pad, top + bh)
        }
    }

    private fun hitTest(x: Float, y: Float): Region {
        ensureRects()
        if (visualState == OrbVisualState.HIDDEN) return Region.NONE
        if (visualState == OrbVisualState.APPROVAL) {
            if (approveRect.contains(x, y)) return Region.APPROVE
            if (denyRect.contains(x, y)) return Region.DENY
            return if (capsuleRect.contains(x, y)) Region.BODY else Region.NONE
        }
        if (shouldShowOrbPauseButton(visualState, expandedByTap) && pauseRect.contains(x, y)) return Region.PAUSE
        return if (capsuleRect.contains(x, y)) Region.BODY else Region.NONE
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (visualState == OrbVisualState.HIDDEN) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                longPressFired = false
                downRegion = hitTest(event.x, event.y)
                if (downRegion != Region.NONE) {
                    pressed = true
                    invalidate()
                    if (downRegion == Region.BODY) {
                        postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                    }
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (downRegion != Region.NONE) {
                    val slop = ViewConfiguration.get(context).scaledTouchSlop
                    if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) {
                        removeCallbacks(longPressRunnable)
                        if (pressed) {
                            pressed = false
                            invalidate()
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                val wasPressed = pressed
                pressed = false
                invalidate()
                if (!longPressFired && wasPressed && hitTest(event.x, event.y) == downRegion) {
                    when (downRegion) {
                        Region.PAUSE -> {
                            performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                            listener?.onOrbPauseClick()
                            performClick()
                        }
                        Region.APPROVE -> {
                            performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                            listener?.onOrbApproveClick()
                            performClick()
                        }
                        Region.DENY -> {
                            performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                            listener?.onOrbDenyClick()
                            performClick()
                        }
                        Region.BODY -> {
                            listener?.onOrbBodyTap()
                            performClick()
                        }
                        Region.NONE -> {}
                    }
                }
                downRegion = Region.NONE
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                pressed = false
                downRegion = Region.NONE
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPressRunnable)
        super.onDetachedFromWindow()
    }

    // ---- Drawing ----

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        ensureRects()
        if (visualState == OrbVisualState.HIDDEN) return
        val scale = if (pressed) 0.97f else 1f
        canvas.save()
        canvas.scale(scale, scale, w / 2f, h / 2f)
        if (visualState == OrbVisualState.APPROVAL) drawApprovalCard(canvas, w, h)
        else drawCapsule(canvas, w, h)
        canvas.restore()
    }

    private fun drawCapsule(canvas: Canvas, w: Float, h: Float) {
        val radius = h / 2f
        tmpRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(tmpRect, radius, radius, capsulePaint)
        canvas.drawRoundRect(tmpRect, radius, radius, capsuleStroke)
        val expanded = isOrbExpanded(visualState, expandedByTap)
        if (!expanded) {
            val cx = w / 2f
            val cy = h * 0.40f
            val r = h * 0.205f
            drawCharacter(canvas, cx, cy, r, visualState, phaseMs, reducedMotion)
            return
        }
        val r = h * 0.185f
        val cx = if (rtl) w - dp(34f) else dp(34f)
        val cy = h * 0.36f
        drawCharacter(canvas, cx, cy, r, visualState, phaseMs, reducedMotion)

        val showPause = shouldShowOrbPauseButton(visualState, expandedByTap)
        val gap = dp(10f)
        val label = stateLabel()
        val textLeft: Float
        val textRight: Float
        if (rtl) {
            textLeft = if (showPause) pauseRect.right + gap else dp(12f)
            textRight = cx - r * 1.7f - gap
        } else {
            textLeft = cx + r * 1.7f + gap
            textRight = if (showPause) pauseRect.left - gap else w - dp(12f)
        }
        val maxW = (textRight - textLeft).coerceAtLeast(1f)
        val baseline = h / 2f - (stateTextPaint.ascent() + stateTextPaint.descent()) / 2f
        stateTextPaint.textAlign = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
        val tx = if (rtl) textRight else textLeft
        val text = TextUtils.ellipsize(label, stateTextPaint, maxW, TextUtils.TruncateAt.END).toString()
        canvas.drawText(text, tx, baseline, stateTextPaint)

        if (showPause) {
            canvas.drawRoundRect(pauseRect, dp(24f), dp(24f), buttonFillPaint)
            val btnLabel = context.getString(
                if (visualState == OrbVisualState.PAUSED) R.string.orb_action_resume else R.string.orb_action_pause
            )
            val by = pauseRect.centerY() - (buttonTextPaint.ascent() + buttonTextPaint.descent()) / 2f
            canvas.drawText(btnLabel, pauseRect.centerX(), by, buttonTextPaint)
        }
    }

    private fun drawApprovalCard(canvas: Canvas, w: Float, h: Float) {
        tmpRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(tmpRect, dp(24f), dp(24f), capsulePaint)
        canvas.drawRoundRect(tmpRect, dp(24f), dp(24f), approvalStroke)

        val pad = dp(12f)
        val r = dp(14f)
        val cx = if (rtl) w - pad - r * 1.7f else pad + r * 1.7f
        val cy = pad + r + dp(6f)
        drawCharacter(canvas, cx, cy, r, OrbVisualState.APPROVAL, phaseMs, reducedMotion)

        val gap = dp(8f)
        val textLeft: Float
        val textRight: Float
        if (rtl) {
            textLeft = pad
            textRight = cx - r * 1.75f - gap
        } else {
            textLeft = cx + r * 1.75f + gap
            textRight = w - pad
        }
        val maxW = (textRight - textLeft).coerceAtLeast(1f)
        val alignRight = rtl
        val titleX = if (alignRight) textRight else textLeft
        val title = approvalTitle?.toString().orEmpty().ifBlank { context.getString(R.string.orb_approval_title_default) }
        approvalTitlePaint.textAlign = if (alignRight) Paint.Align.RIGHT else Paint.Align.LEFT
        val titleText = TextUtils.ellipsize(title, approvalTitlePaint, maxW, TextUtils.TruncateAt.END).toString()
        canvas.drawText(titleText, titleX, dp(32f), approvalTitlePaint)

        val detail = approvalDetail?.toString().orEmpty()
        if (detail.isNotBlank()) {
            approvalDetailPaint.textAlign = if (alignRight) Paint.Align.RIGHT else Paint.Align.LEFT
            val detailText = TextUtils.ellipsize(detail, approvalDetailPaint, maxW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(detailText, titleX, dp(53f), approvalDetailPaint)
        }

        // Countdown bar (60 s)
        val barTop = dp(80f)
        val barH = dp(5f)
        tmpRect.set(pad, barTop, w - pad, barTop + barH)
        canvas.drawRoundRect(tmpRect, barH / 2f, barH / 2f, trackPaint)
        val frac = approvalFraction.coerceIn(0f, 1f)
        if (frac > 0f) {
            val fullW = tmpRect.width()
            val fillW = (fullW * frac).coerceAtLeast(barH)
            if (rtl) tmpRect2.set(w - pad - fillW, barTop, w - pad, barTop + barH)
            else tmpRect2.set(pad, barTop, pad + fillW, barTop + barH)
            canvas.drawRoundRect(tmpRect2, barH / 2f, barH / 2f, fillPaint)
        }

        // Approve / Deny buttons
        canvas.drawRoundRect(approveRect, dp(24f), dp(24f), buttonFillPaint)
        val approveLabel = context.getString(R.string.orb_action_approve)
        val ay = approveRect.centerY() - (buttonTextPaint.ascent() + buttonTextPaint.descent()) / 2f
        canvas.drawText(approveLabel, approveRect.centerX(), ay, buttonTextPaint)

        canvas.drawRoundRect(denyRect, dp(24f), dp(24f), buttonStrokePaint)
        val denyLabel = context.getString(R.string.orb_action_deny)
        val dy = denyRect.centerY() - (denyTextPaint.ascent() + denyTextPaint.descent()) / 2f
        canvas.drawText(denyLabel, denyRect.centerX(), dy, denyTextPaint)
    }

    private fun stateLabel(): CharSequence = when (visualState) {
        OrbVisualState.IDLE -> context.getString(R.string.orb_state_idle)
        OrbVisualState.READING -> context.getString(R.string.orb_state_reading)
        OrbVisualState.ACTIVE_CONTROL -> context.getString(R.string.orb_state_control, actionLabel?.toString().orEmpty())
        OrbVisualState.PAUSED -> context.getString(R.string.orb_state_paused)
        else -> ""
    }

    private fun bodyContentDescription(): String = when (visualState) {
        OrbVisualState.HIDDEN -> ""
        OrbVisualState.IDLE -> if (expandedByTap) {
            context.getString(R.string.orb_cd_body_expanded, context.getString(R.string.orb_state_idle))
        } else {
            context.getString(R.string.orb_cd_body_idle)
        }
        OrbVisualState.READING -> if (expandedByTap) {
            context.getString(R.string.orb_cd_body_expanded, context.getString(R.string.orb_state_reading))
        } else {
            context.getString(R.string.orb_cd_body_reading)
        }
        OrbVisualState.ACTIVE_CONTROL -> context.getString(R.string.orb_cd_body_control, actionLabel?.toString().orEmpty())
        OrbVisualState.PAUSED -> if (expandedByTap) {
            context.getString(R.string.orb_cd_body_expanded, context.getString(R.string.orb_state_paused))
        } else {
            context.getString(R.string.orb_cd_body_paused)
        }
        OrbVisualState.APPROVAL -> {
            val title = approvalTitle?.toString().orEmpty().ifBlank { context.getString(R.string.orb_approval_title_default) }
            val detail = approvalDetail?.toString().orEmpty()
            val secs = ((approvalRemainingMs + 999L) / 1000L).coerceAtLeast(0L).toInt()
            if (detail.isBlank()) context.getString(R.string.orb_cd_body_approval_nodetail, title, secs)
            else context.getString(R.string.orb_cd_body_approval, title, detail, secs)
        }
    }

    private fun ensureShaders(r: Float) {
        if (abs(shaderRadius - r) < 0.01f && bodyShader != null) return
        shaderRadius = r
        glowShader = RadialGradient(
            0f, 0f, r * 2.35f,
            intArrayOf(0x66FFB13B, 0x2EFF9F2E, 0x00FF9F2E),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        bodyShader = RadialGradient(
            -r * 0.35f, -r * 0.38f, r * 1.55f,
            intArrayOf(GOLD, AMBER_BRIGHT, ORANGE),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        emberShader = RadialGradient(
            -r * 0.25f, -r * 0.28f, r * 1.5f,
            intArrayOf(0xFFD09A55.toInt(), 0xFF8A4E20.toInt(), 0xFF3B2415.toInt()),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    /**
     * Draws the fireball character: glow, flame tongues, body, eyes, tiny laptop, hands, sparks.
     * (cx, cy) is the fireball center; r is its radius in px.
     */
    private fun drawCharacter(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        state: OrbVisualState,
        phase: Float,
        reduced: Boolean
    ) {
        ensureShaders(r)
        val paused = state == OrbVisualState.PAUSED
        val alert = state == OrbVisualState.APPROVAL
        val working = state == OrbVisualState.READING || state == OrbVisualState.ACTIVE_CONTROL
        val animated = !reduced && !paused

        // Soft glow halo
        glowPaint.shader = glowShader
        glowPaint.alpha = if (paused) 70 else 255
        canvas.save()
        canvas.translate(cx, cy)
        canvas.drawCircle(0f, 0f, r * 2.35f, glowPaint)
        canvas.restore()

        // Flame tongues (none while paused: calm ember)
        if (!paused) {
            drawFlames(canvas, cx, cy, r, phase, animated)
        }

        // Breathing body
        val breath = OrbAnimationMath.breathScale(phase, reduced || paused)
        canvas.save()
        canvas.scale(breath, breath, cx, cy)
        bodyPaint.shader = if (paused) emberShader else bodyShader
        bodyPaint.alpha = if (paused) 235 else 255
        canvas.drawCircle(cx, cy, r, bodyPaint)
        if (!paused) {
            // Warm rim highlight
            canvas.drawArc(rectOf(cx - r * 0.72f, cy - r * 0.78f, cx + r * 0.55f, cy + r * 0.3f), 200f, 62f, false, rimPaint(r))
        }
        drawEyes(canvas, cx, cy, r, state, phase, reduced || paused)
        canvas.restore()

        // Laptop + hands
        val laptopW = r * 2.25f
        val laptopH = r * 0.88f
        val laptopX = cx
        val laptopY = cy + r * 1.42f
        drawLaptop(canvas, laptopX, laptopY, laptopW, laptopH, alert)
        drawHands(canvas, cx, cy, r, laptopX, laptopY, laptopW, laptopH, state, phase, reduced)

        // Sparks while reading / controlling
        if (working && animated) {
            val count = 3
            for (i in 0 until count) {
                val s = OrbAnimationMath.spark(phase, i, count, false)
                if (s.alpha <= 0.01f) continue
                sparkPaint.alpha = (s.alpha * 230f).toInt().coerceIn(0, 255)
                val sx = laptopX - laptopW * 0.42f + s.xNorm * laptopW * 0.84f
                val sy = laptopY - laptopH * 0.9f - s.yNorm * r * 1.35f
                canvas.drawCircle(sx, sy, dp(1.1f) + r * 0.085f * s.size, sparkPaint)
            }
            sparkPaint.alpha = 255
        }
    }

    private fun rimPaint(r: Float): Paint {
        rimStroke.strokeWidth = dp(1.1f)
        return rimStroke
    }

    private val rimStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0x88FFF3D0.toInt()
    }

    private fun drawFlames(canvas: Canvas, cx: Float, cy: Float, r: Float, phase: Float, animated: Boolean) {
        val tongues = 4
        for (pass in 0 until 2) {
            val scale = if (pass == 0) 1f else 0.58f
            val paint = when (pass) {
                0 -> flameOuterPaint
                1 -> flameInnerPaint
                else -> flameCorePaint
            }
            paint.alpha = if (pass == 0) 235 else 250
            for (i in 0 until tongues) {
                val t = i - (tongues - 1) / 2f
                val sway = OrbAnimationMath.flameSway(phase, i, !animated)
                val baseX = cx + t * r * 0.46f * scale
                val baseY = cy - r * 0.55f
                val height = r * (1.05f + 0.18f * (i % 2) + 0.26f * sway) * scale
                val tipX = baseX + (sway * 0.42f + t * 0.12f) * r * scale
                val tipY = baseY - height
                val halfW = r * 0.30f * scale
                flamePath.reset()
                flamePath.moveTo(baseX - halfW, baseY)
                flamePath.cubicTo(
                    baseX - halfW * 1.15f, baseY - height * 0.45f,
                    tipX - halfW * 0.45f, tipY + height * 0.28f,
                    tipX, tipY
                )
                flamePath.cubicTo(
                    tipX + halfW * 0.45f, tipY + height * 0.30f,
                    baseX + halfW * 1.15f, baseY - height * 0.45f,
                    baseX + halfW, baseY
                )
                flamePath.close()
                canvas.drawPath(flamePath, paint)
            }
        }
        // Small golden core flicker
        val coreSway = OrbAnimationMath.flameSway(phase, 9, !animated)
        flameCorePaint.alpha = 200
        canvas.drawOval(
            rectOf(
                cx - r * 0.34f + coreSway * r * 0.05f, cy - r * 1.18f,
                cx + r * 0.34f + coreSway * r * 0.05f, cy - r * 0.55f
            ),
            flameCorePaint
        )
    }

    private fun drawEyes(canvas: Canvas, cx: Float, cy: Float, r: Float, state: OrbVisualState, phase: Float, reduced: Boolean) {
        val paused = state == OrbVisualState.PAUSED
        val alert = state == OrbVisualState.APPROVAL
        val working = state == OrbVisualState.READING || state == OrbVisualState.ACTIVE_CONTROL
        val blink = if (paused) 1f else OrbAnimationMath.blinkAmount(phase, reduced)
        val openness = (1f - blink).coerceIn(0f, 1f)
        val eyeW = r * (if (alert) 0.36f else 0.32f)
        val eyeH = r * (if (alert) 0.42f else 0.38f) * maxOf(openness, 0.08f)
        val leftX = cx - r * 0.36f
        val rightX = cx + r * 0.36f
        val eyeY = cy - r * 0.06f
        if (openness <= 0.22f) {
            // Closed eyes: gentle arcs
            eyeLinePaint.alpha = if (paused) 150 else 235
            canvas.drawArc(rectOf(leftX - eyeW, eyeY - eyeH * 0.8f, leftX + eyeW, eyeY + eyeH * 1.2f), 200f, 140f, false, eyeLinePaint)
            canvas.drawArc(rectOf(rightX - eyeW, eyeY - eyeH * 0.8f, rightX + eyeW, eyeY + eyeH * 1.2f), 200f, 140f, false, eyeLinePaint)
            return
        }
        eyePaint.alpha = if (paused) 170 else 255
        canvas.drawOval(rectOf(leftX - eyeW, eyeY - eyeH, leftX + eyeW, eyeY + eyeH), eyePaint)
        canvas.drawOval(rectOf(rightX - eyeW, eyeY - eyeH, rightX + eyeW, eyeY + eyeH), eyePaint)
        // Gaze: look down at the laptop while working, straight ahead when alert/idle
        val gazeY = if (working) eyeH * 0.38f else 0f
        val gazeX = if (working) -r * 0.03f else 0f
        val pupilR = r * (if (alert) 0.115f else 0.105f)
        pupilPaint.alpha = if (paused) 140 else 235
        canvas.drawCircle(leftX + gazeX, eyeY + gazeY, pupilR, pupilPaint)
        canvas.drawCircle(rightX + gazeX, eyeY + gazeY, pupilR, pupilPaint)
        // Tiny catchlights
        eyePaint.alpha = 230
        val hi = pupilR * 0.38f
        canvas.drawCircle(leftX + gazeX + pupilR * 0.35f, eyeY + gazeY - pupilR * 0.35f, hi, eyePaint)
        canvas.drawCircle(rightX + gazeX + pupilR * 0.35f, eyeY + gazeY - pupilR * 0.35f, hi, eyePaint)
    }

    private fun drawLaptop(canvas: Canvas, cx: Float, cy: Float, w: Float, h: Float, alert: Boolean) {
        // Screen (dark green) with a thin glowing line
        tmpRect.set(cx - w / 2f, cy - h * 0.88f, cx + w / 2f, cy)
        canvas.drawRoundRect(tmpRect, dp(2f), dp(2f), laptopPaint)
        val inset = dp(1.4f)
        tmpRect2.set(tmpRect.left + inset, tmpRect.top + inset, tmpRect.right - inset, tmpRect.bottom - inset)
        canvas.drawRoundRect(tmpRect2, dp(1.5f), dp(1.5f), laptopLinePaint)
        // Keyboard base
        tmpRect.set(cx - w * 0.60f, cy, cx + w * 0.60f, cy + h * 0.32f)
        canvas.drawRoundRect(tmpRect, dp(1.5f), dp(1.5f), laptopBasePaint)
        if (alert) {
            // Alert glint on the screen edge
            laptopLinePaint.alpha = 255
            canvas.drawLine(cx - w * 0.3f, cy - h * 0.44f, cx + w * 0.3f, cy - h * 0.44f, laptopLinePaint)
            laptopLinePaint.alpha = 210
        }
    }

    private fun drawHands(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        laptopX: Float,
        laptopY: Float,
        laptopW: Float,
        laptopH: Float,
        state: OrbVisualState,
        phase: Float,
        reduced: Boolean
    ) {
        val paused = state == OrbVisualState.PAUSED
        val alert = state == OrbVisualState.APPROVAL
        val working = state == OrbVisualState.READING || state == OrbVisualState.ACTIVE_CONTROL
        val handR = r * 0.21f
        if (alert) {
            // Both hands raised in alert
            val lx = cx - r * 1.15f
            val rx = cx + r * 1.15f
            val hy = cy - r * 0.62f
            canvas.drawCircle(lx, hy, handR, handPaint)
            canvas.drawCircle(lx, hy, handR, handStroke)
            canvas.drawCircle(rx, hy, handR, handPaint)
            canvas.drawCircle(rx, hy, handR, handStroke)
            return
        }
        val baseY = laptopY + laptopH * 0.12f
        val lx = laptopX - laptopW * 0.26f
        val rx = laptopX + laptopW * 0.26f
        val bobAmp = if (working) r * 0.24f else 0f
        val leftBob = OrbAnimationMath.handOffset(phase, true, reduced || paused) * bobAmp
        val rightBob = OrbAnimationMath.handOffset(phase, false, reduced || paused) * bobAmp
        val leftY = baseY + leftBob
        val rightY = baseY + rightBob
        canvas.drawCircle(lx, leftY, handR, handPaint)
        canvas.drawCircle(lx, leftY, handR, handStroke)
        canvas.drawCircle(rx, rightY, handR, handPaint)
        canvas.drawCircle(rx, rightY, handR, handStroke)
    }

    companion object {
        private const val VID_BODY = 1
        private const val VID_PAUSE = 2
        private const val VID_APPROVE = 3
        private const val VID_DENY = 4

        // Brand palette + fireball warmth (no purple, no glow outside the character's own halo).
        val CAPSULE_BG = 0xFF1C3127.toInt()
        val CAPSULE_STROKE = 0xFF3C5F4E.toInt()
        val AMBER = 0xFFC88A2B.toInt()
        val AMBER_BRIGHT = 0xFFF59E0B.toInt()
        val GOLD = 0xFFFFD36E.toInt()
        val ORANGE = 0xFFE05A1E.toInt()
        val CREAM = 0xFFF3EDE0.toInt()
        val MUTED_LIGHT = 0xFFB9C9BE.toInt()
        val LAPTOP = 0xFF2F4F3F.toInt()
        val LAPTOP_BASE = 0xFF3E6450.toInt()
        val HAND = 0xFFFFE6B8.toInt()
        val TRACK = 0xFF2F4F3F.toInt()
    }
}
