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

/**
 * Small bar shown while a control action runs: tool name and a Pause button. It is a
 * TYPE_ACCESSIBILITY_OVERLAY window of this app, so it needs no overlay permission, and WindowPolicy
 * lets exactly that kind of window through for control.
 */
internal class ControlIndicator(private val service: AccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private var view: LinearLayout? = null
    private var label: TextView? = null
    private val hide = Runnable { remove() }

    @Volatile var showing = false
        private set

    fun show(tool: String) {
        main.post {
            try {
                if (view == null) create()
                label?.text = service.getString(R.string.control_indicator_running, tool)
                main.removeCallbacks(hide)
                main.postDelayed(hide, 4000)
                showing = true
            } catch (_: Exception) { /* overlay refused: the action still runs, the indicator is best effort */ }
        }
    }

    private fun create() {
        val wm = service.getSystemService(AccessibilityService.WINDOW_SERVICE) as WindowManager
        val text = TextView(service).apply { setTextColor(0xFFFFFFFF.toInt()); textSize = 14f; setPadding(24, 12, 24, 12) }
        val pause = Button(service).apply {
            setText(R.string.control_indicator_pause)
            setOnClickListener {
                Prefs.prefs(service).edit().putBoolean(Prefs.KEY_PAUSE, true).commit()
                ApprovalGate.queue.cancelAll()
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
        val v = view ?: return
        view = null
        try {
            (service.getSystemService(AccessibilityService.WINDOW_SERVICE) as WindowManager).removeView(v)
        } catch (_: Exception) {}
    }
}