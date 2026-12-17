package com.amnabd.nabdphone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Canvas-only fireball mascot for the first-run onboarding hero.
 *
 * It is not clickable and owns no timers: the controller drives [render] with elapsed time.
 * The character mirrors FireballOrbView's identity (orange/amber/gold flame, cream eyes, dark
 * green laptop, cream hands) but is drawn at welcome size on a dark panel.
 *
 * Lifecycle: static final frame when reduced motion or when elapsed passes MORPH_END_MS plus bob.
 * Character is symmetric, so RTL does not mirror it. No touch handling.
 */
class OnboardingMascotView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        contentDescription = null
        isFocusable = false
        isClickable = false
    }

    private var elapsedMs = OnboardingMotionState.MORPH_END_MS
    private var reducedMotion = false

    private val cfg = Density(context)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        isFilterBitmap = false
    }
    private val flameOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val flameInner = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val flameCore = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pupilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = cfg.dp(1.2f)
        strokeCap = Paint.Cap.ROUND
    }
    private val laptopPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val laptopLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = cfg.dp(1.6f)
        color = 0xFF7FA68C.toInt()
    }
    private val laptopBase = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val flamePath = Path()
    private val tmpRect = RectF()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Character height is driven by the view height, so resizes keep the identity at welcome size.
        bodyPaint.color = Palette.AMBER
        invalidate()
    }

    /**
     * Stores the timeline position and redraws. Call from the controller's frame loop.
     * Safe to call with any long (including negative/huge) and with either motion setting.
     */
    fun render(elapsedMs: Long, reducedMotion: Boolean) {
        this.elapsedMs = elapsedMs
        this.reducedMotion = reducedMotion
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val bob = OnboardingMotionState.floatOffsetDp(elapsedMs, reducedMotion) * resources.displayMetrics.density
        val cy = h * 0.62f + bob

        val dot = OnboardingMotionState.dotScale(elapsedMs, reducedMotion)
        val glow = OnboardingMotionState.glowAlpha(elapsedMs, reducedMotion)
        val morph = OnboardingMotionState.morphProgress(elapsedMs, reducedMotion)
        val charR = (h * 0.16f).coerceAtLeast(cfg.dp(10f))
        val dotR = (h * 0.185f).coerceAtLeast(cfg.dp(10f))

        // Soft outer halo, scaled with dot so it grows with the glowing dot.
        haloPaint.color = Palette.AMBER
        haloPaint.alpha = (glow * 120f).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, dotR * 2.2f, haloPaint)

        // Glowing amber dot behind everything while the character is forming.
        val dotAlpha = if (morph > 0.99f) 0 else 255
        dotPaint.color = Palette.AMBER_BRIGHT
        dotPaint.alpha = dotAlpha
        canvas.drawCircle(cx, cy, dotR * dot, dotPaint)

        if (morph <= 0.001f) return

        // Character alpha ramps in with the morph (0 while still a dot, 1 once formed).
        val bodyAlpha = (morph * 255f).toInt().coerceIn(0, 255)

        // Flame body: layered orange outer, amber inner, gold core, tucked behind the body.
        flameOuter.color = Palette.ORANGE
        flameOuter.alpha = bodyAlpha
        flameInner.color = Palette.AMBER_BRIGHT
        flameInner.alpha = (bodyAlpha * 0.95f).toInt()
        flameCore.color = Palette.GOLD
        flameCore.alpha = (bodyAlpha * 0.85f).toInt()

        val flameBaseY = cy - charR * 0.35f
        val flameHeight = charR * 2.1f
        val tongueCount = 4
        for (pass in 0 until 2) {
            val scale = if (pass == 0) 1f else 0.6f
            val paint = if (pass == 0) flameOuter else flameInner
            paint.alpha = if (pass == 0) bodyAlpha else (bodyAlpha * 0.9f).toInt()
            for (i in 0 until tongueCount) {
                val t = i - (tongueCount - 1) / 2f
                val sway = Math.sin((elapsedMs / 900.0) * 2 * Math.PI + i * 1.7).toFloat()
                    .coerceIn(-1f, 1f) * (if (reducedMotion) 0f else 0.22f)
                val baseX = cx + t * charR * 0.5f * scale
                val tipX = baseX + sway * charR * 0.4f
                val tipY = flameBaseY - flameHeight * (0.85f + 0.15f * (i % 2)) * scale
                val halfW = charR * 0.34f * scale
                flamePath.reset()
                flamePath.moveTo(baseX - halfW, flameBaseY)
                flamePath.cubicTo(
                    baseX - halfW * 1.2f, flameBaseY - flameHeight * 0.45f * scale,
                    tipX - halfW * 0.5f, tipY + flameHeight * 0.3f,
                    tipX, tipY
                )
                flamePath.cubicTo(
                    tipX + halfW * 0.5f, tipY + flameHeight * 0.3f,
                    baseX + halfW * 1.2f, flameBaseY - flameHeight * 0.45f * scale,
                    baseX + halfW, flameBaseY
                )
                flamePath.close()
                canvas.drawPath(flamePath, paint)
            }
        }
        // Gold core flicker
        flameCore.alpha = (bodyAlpha * 0.9f).toInt()
        val coreSway = Math.sin(elapsedMs.toDouble() / 700.0).toFloat() * charR * 0.05f
        tmpRect.set(
            cx - charR * 0.36f + coreSway,
            flameBaseY - flameHeight * 0.95f,
            cx + charR * 0.36f + coreSway,
            flameBaseY - flameHeight * 0.45f
        )
        canvas.drawRoundRect(tmpRect, charR * 0.25f, charR * 0.25f, flameCore)

        // Body (rounded fireball) behind the eyes.
        bodyPaint.color = Palette.AMBER
        bodyPaint.alpha = bodyAlpha
        canvas.drawCircle(cx, cy, charR, bodyPaint)

        // Cream eyes with dark pupils (character looks at the laptop below).
        eyePaint.color = Palette.CREAM
        pupilPaint.color = Palette.CAPSULE_BG
        val openness = if (reducedMotion) 1f else 0.9f
        val eyeW = charR * 0.34f
        val eyeH = charR * 0.42f * openness
        val eyeY = cy - charR * 0.1f
        val leftX = cx - charR * 0.38f
        val rightX = cx + charR * 0.38f
        eyePaint.alpha = bodyAlpha
        pupilPaint.alpha = (bodyAlpha * 0.9f).toInt()
        canvas.drawOval(
            RectF(leftX - eyeW, eyeY - eyeH, leftX + eyeW, eyeY + eyeH), eyePaint
        )
        canvas.drawOval(
            RectF(rightX - eyeW, eyeY - eyeH, rightX + eyeW, eyeY + eyeH), eyePaint
        )
        val pupilR = charR * 0.12f
        val gazeX = -charR * 0.02f
        val gazeY = charR * 0.1f
        canvas.drawCircle(leftX + gazeX, eyeY + gazeY, pupilR, pupilPaint)
        canvas.drawCircle(rightX + gazeX, eyeY + gazeY, pupilR, pupilPaint)
        // Catchlights
        val hi = pupilR * 0.4f
        eyePaint.alpha = (bodyAlpha * 0.9f).toInt()
        canvas.drawCircle(leftX + gazeX + pupilR * 0.35f, eyeY + gazeY - pupilR * 0.35f, hi, eyePaint)
        canvas.drawCircle(rightX + gazeX + pupilR * 0.35f, eyeY + gazeY - pupilR * 0.35f, hi, eyePaint)

        // Laptop in front: dark green screen + base, symmetric across the center.
        val laptopW = charR * 2.4f
        val laptopH = charR * 0.9f
        val laptopY = cy + charR * 1.42f
        laptopPaint.color = Palette.LAPTOP
        laptopPaint.alpha = bodyAlpha
        laptopBase.color = Palette.LAPTOP
        laptopBase.alpha = (bodyAlpha * 0.9f).toInt()
        tmpRect.set(cx - laptopW / 2f, laptopY - laptopH * 0.88f, cx + laptopW / 2f, laptopY)
        canvas.drawRoundRect(tmpRect, cfg.dp(2f), cfg.dp(2f), laptopPaint)
        laptopLine.alpha = bodyAlpha
        tmpRect.set(
            tmpRect.left + cfg.dp(1.4f), tmpRect.top + cfg.dp(1.4f),
            tmpRect.right - cfg.dp(1.4f), tmpRect.bottom - cfg.dp(1.4f)
        )
        canvas.drawRoundRect(tmpRect, cfg.dp(1.5f), cfg.dp(1.5f), laptopLine)
        tmpRect.set(cx - laptopW * 0.60f, laptopY, cx + laptopW * 0.60f, laptopY + laptopH * 0.32f)
        canvas.drawRoundRect(tmpRect, cfg.dp(1.5f), cfg.dp(1.5f), laptopBase)

        // Tiny hands resting on the laptop corners.
        val handR = charR * 0.21f
        handPaint.color = Palette.HAND
        handStroke.color = Palette.CAPSULE_BG
        val baseY = laptopY + laptopH * 0.12f
        val lx = cx - laptopW * 0.26f
        val rx = cx + laptopW * 0.26f
        handPaint.alpha = (bodyAlpha * 0.95f).toInt()
        handStroke.alpha = bodyAlpha
        canvas.drawCircle(lx, baseY, handR, handPaint)
        canvas.drawCircle(lx, baseY, handR, handStroke)
        canvas.drawCircle(rx, baseY, handR, handPaint)
        canvas.drawCircle(rx, baseY, handR, handStroke)

        // A couple of warm sparks above the character, fenced to this view.
        sparkPaint.color = Palette.GOLD
        val sparkCount = 3
        for (i in 0 until sparkCount) {
            val s = spark(elapsedMs, i, sparkCount, reducedMotion)
            if (s.alpha <= 0.01f) continue
            sparkPaint.alpha = (s.alpha * 220f).toInt().coerceIn(0, 255)
            val sx = cx - laptopW * 0.42f + (s.xNorm * laptopW * 0.84f)
            val sy = laptopY - laptopH * 0.95f - (s.yNorm * charR * 1.35f)
            canvas.drawCircle(sx, sy, cfg.dp(1.2f) + charR * 0.08f * s.size, sparkPaint)
        }
        sparkPaint.alpha = 255
    }

    private data class Spark(val xNorm: Float, val yNorm: Float, val alpha: Float, val size: Float)

    private fun spark(t: Long, index: Int, count: Int, reduced: Boolean): Spark {
        if (reduced) return Spark(0f, 0f, 0f, 0f)
        val period = 1600f
        val offset = (index % count) * (period / count)
        val life = ((t % period) - offset + period) % period
        val p = life / period
        val alpha = (if (p < 0.15f) p / 0.15f else if (p > 0.8f) (1f - p) / 0.2f else 1f)
            .coerceIn(0f, 1f)
        val size = if (p < 0.2f) p / 0.2f else 1f
        return Spark(
            xNorm = (0.5f + Math.sin(index.toDouble() * 2.3).toFloat() * 0.5f).coerceIn(0f, 1f),
            yNorm = 1f - p,
            alpha = alpha,
            size = size
        )
    }

    private class Density(context: Context) {
        val density: Float = context.resources.displayMetrics.density
        fun dp(value: Float): Float = value * density
        fun dp(value: Int): Float = value * density
    }

    private object Palette {
        val CAPSULE_BG = 0xFF1C3127.toInt()
        val AMBER = 0xFFC88A2B.toInt()
        val AMBER_BRIGHT = 0xFFF59E0B.toInt()
        val GOLD = 0xFFFFD36E.toInt()
        val ORANGE = 0xFFE05A1E.toInt()
        val CREAM = 0xFFF3EDE0.toInt()
        val HAND = 0xFFFFE6B8.toInt()
        val LAPTOP = 0xFF2F4F3F.toInt()
    }
}