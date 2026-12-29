package com.amnabd.nabdphone

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.min
import kotlin.math.sin

/**
 * Full-screen luminous frame drawn on a transparent overlay window.
 * Only the edges glow: a rounded-rect stroke with a soft gradient whose
 * brightness breathes gently. The center stays fully transparent.
 * The window itself is FLAG_NOT_TOUCHABLE, so this view never sees touches.
 */
internal class GlowFrameView(context: Context) : View(context) {

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        isFocusable = false
        isClickable = false
        isLongClickable = false
    }

    /** 0f hidden .. 1f strongest. Set by the controller. */
    var intensity: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    /** Animation phase in ms, advanced by the controller's frame loop. */
    var phaseMs: Float = 0f

    var reducedMotion: Boolean = false

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val base = intensity
        if (base <= 0.01f || width == 0 || height == 0) return
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        // Gentle breathing: +/-18% around the base intensity, ~2.4s period.
        val breath = if (reducedMotion) 1f
            else 1f + 0.18f * sin(phaseMs / 2400f * 2f * Math.PI.toFloat())
        val alpha = (base * breath).coerceIn(0f, 1f)

        val inset = 3f * density
        rect.set(inset, inset, width - inset, height - inset)
        val radius = 28f * density

        // Outer soft halo pass.
        paint.strokeWidth = 10f * density
        paint.shader = gradient(width, height, (90 * alpha).toInt())
        canvas.drawRoundRect(rect, radius, radius, paint)

        // Inner brighter core pass.
        paint.strokeWidth = 3.5f * density
        paint.shader = gradient(width, height, (200 * alpha).toInt())
        canvas.drawRoundRect(rect, radius, radius, paint)
        paint.shader = null
    }

    private fun gradient(w: Int, h: Int, alpha: Int): LinearGradient {
        val a = alpha.coerceIn(0, 255)
        fun color(rgb: Int) = (a shl 24) or rgb
        // Deep teal -> warm amber -> teal, echoing the orb's fireball palette.
        return LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(color(0x1F8A70), color(0xF2A541), color(0x1F8A70)),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            min(MeasureSpec.getSize(widthMeasureSpec), 4096),
            min(MeasureSpec.getSize(heightMeasureSpec), 4096)
        )
    }
}
