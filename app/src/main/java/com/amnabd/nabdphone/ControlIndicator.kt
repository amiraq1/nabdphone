package com.amnabd.nabdphone

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.amnabd.nabdphone.motion.Motion
import com.amnabd.nabdphone.motion.MotionPresets
import com.amnabd.nabdphone.motion.SpringAnimator
import com.amnabd.nabdphone.motion.SpringValue

/**
 * Small bar shown while a control action runs: tool name and a Pause button. It is a
 * TYPE_ACCESSIBILITY_OVERLAY window of this app, so it needs no overlay permission, and WindowPolicy
 * lets exactly that kind of window through for control.
 */
internal class ControlIndicator(private val service: AccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private var view: LinearLayout? = null
    private var label: TextView? = null
    private var entranceAnim: SpringAnimator? = null
    private var labelAnim: SpringAnimator? = null
    private val hide = Runnable { remove() }

    @Volatile var showing = false
        private set

    fun show(tool: String) {
        main.post {
            try {
                val created = view == null
                if (created) create()
                val nextText = service.getString(R.string.control_indicator_running, tool)
                val tv = label
                if (tv != null) {
                    if (created || Motion.reducedMotion(service)) {
                        labelAnim?.cancel()
                        tv.text = nextText
                        tv.alpha = 1f
                    } else {
                        Motion.crossfadeText(tv, nextText, reduced = false) { anim ->
                            labelAnim?.cancel()
                            labelAnim = anim
                        }
                    }
                }
                if (created) {
                    animateEntrance()
                }
                main.removeCallbacks(hide)
                main.postDelayed(hide, 4000)
                showing = true
            } catch (_: Exception) { /* overlay refused: the action still runs, the indicator is best effort */ }
        }
    }

    private fun animateEntrance() {
        val v = view ?: return
        entranceAnim?.cancel()
        if (Motion.reducedMotion(service)) {
            v.translationY = 0f
            v.alpha = 1f
            return
        }
        val dy = -16f * service.resources.displayMetrics.density
        val ty = SpringValue(dy.toDouble(), MotionPresets.soft).apply { setTarget(0.0) }
        val alpha = SpringValue(0.0, MotionPresets.soft).apply { setTarget(1.0) }
        v.translationY = dy
        v.alpha = 0f
        val anim = SpringAnimator(listOf(ty, alpha), onUpdate = {
            v.translationY = ty.value.toFloat()
            v.alpha = alpha.value.toFloat().coerceIn(0f, 1f)
        })
        entranceAnim = anim
        anim.start()
    }

    private fun create() {
        val wm = service.getSystemService(AccessibilityService.WINDOW_SERVICE) as WindowManager
        val text = TextView(service).apply { setTextColor(0xFFFFFFFF.toInt()); textSize = 14f; setPadding(24, 12, 24, 12) }
        val pause = Button(service).apply {
            setText(R.string.control_indicator_pause)
            setOnClickListener {
                Prefs.prefs(service).edit().putBoolean(Prefs.KEY_PAUSE, true).commit()
                // Cancel the pairing session under the exchange lock (see MainActivity pause).
                AndroidBridgeBackend(service).pausePairing()
                remove()
            }
        }
        val bar = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xE6B3261E.toInt())
            addView(text)
            addView(pause)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = 80 }
        wm.addView(bar, lp)
        view = bar
        label = text
    }

    private fun remove() {
        showing = false
        entranceAnim?.cancel()
        entranceAnim = null
        labelAnim?.cancel()
        labelAnim = null
        val v = view ?: return
        view = null
        try {
            (service.getSystemService(AccessibilityService.WINDOW_SERVICE) as WindowManager).removeView(v)
        } catch (e: Exception) {
            android.util.Log.w("ControlIndicator", "removeView failed: ${e.javaClass.simpleName}")
        }
    }
}