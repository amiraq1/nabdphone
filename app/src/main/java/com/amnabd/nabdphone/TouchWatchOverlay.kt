package com.amnabd.nabdphone

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

/**
 * 1x1 non-touchable TYPE_ACCESSIBILITY_OVERLAY with FLAG_WATCH_OUTSIDE_TOUCH.
 * Never intercepts or blocks user touches, but receives MotionEvent.ACTION_OUTSIDE whenever the
 * screen is touched so [onOutsideTouch] can stop ongoing control fail-closed.
 * If attaching fails, [isAttached] remains false and control refuses fail-closed.
 */
internal class TouchWatchOverlay(
    private val service: AccessibilityService,
    private val onOutsideTouch: () -> Unit
) {
    private val wm: WindowManager? = service.getSystemService(WindowManager::class.java)
    private var view: View? = null

    @Volatile
    private var attached = false

    fun isAttached(): Boolean = attached

    @SuppressLint("ClickableViewAccessibility")
    fun attach(): Boolean {
        if (attached) return true
        val manager = wm ?: return false
        val v = View(service).apply {
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    onOutsideTouch()
                }
                false
            }
        }
        val params = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        return try {
            manager.addView(v, params)
            view = v
            attached = true
            true
        } catch (_: Exception) {
            attached = false
            view = null
            false
        }
    }

    fun detach() {
        attached = false
        val v = view ?: return
        view = null
        try {
            wm?.removeViewImmediate(v)
        } catch (_: Exception) {
        }
    }
}
