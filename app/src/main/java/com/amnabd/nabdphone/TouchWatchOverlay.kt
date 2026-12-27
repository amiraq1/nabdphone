package com.amnabd.nabdphone

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

/**
 * 0x0 non-focusable TYPE_ACCESSIBILITY_OVERLAY with FLAG_WATCH_OUTSIDE_TOUCH (and WITHOUT
 * FLAG_NOT_TOUCHABLE, which would suppress touch delivery). Because its bounds are 0x0 at (0,0),
 * it never intercepts or blocks touches on any app, while WindowManager delivers
 * MotionEvent.ACTION_OUTSIDE whenever the screen is touched.
 * If attaching fails or the view is not attached to a window, [isAttached] is false and control
 * refuses fail-closed.
 */
internal class TouchWatchOverlay(
    private val service: AccessibilityService,
    private val onOutsideTouch: (rawX: Float, rawY: Float, eventTimeMs: Long, deviceId: Int) -> Unit
) {
    private val wm: WindowManager? = service.getSystemService(WindowManager::class.java)
    private var view: View? = null

    @Volatile
    private var attached = false

    fun isAttached(): Boolean = attached && (view?.isAttachedToWindow == true)

    @SuppressLint("ClickableViewAccessibility")
    fun attach(): Boolean {
        if (isAttached()) return true
        val manager = wm ?: return false
        val v = View(service).apply {
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    attached = true
                }

                override fun onViewDetachedFromWindow(v: View) {
                    attached = false
                }
            })
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    onOutsideTouch(event.rawX, event.rawY, event.eventTime, event.deviceId)
                }
                false
            }
        }
        val params = WindowManager.LayoutParams(
            0, 0,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            title = WINDOW_TITLE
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

    companion object {
        const val WINDOW_TITLE = "NabdPhoneTouchGuard"
        const val MAX_SELF_OVERLAY_PX = 4
        const val SYNTHETIC_GRACE_MS = 400L

        /**
         * Identifies our own 0x0 touch-guard overlay when Android reports a null root package.
         * Requires TYPE_ACCESSIBILITY_OVERLAY, exact [WINDOW_TITLE], attached state, and tiny bounds
         * (<= [MAX_SELF_OVERLAY_PX] in both dimensions) so a large spoofed window is never exempted.
         */
        fun resolveWindowPackage(
            windowType: Int,
            rootPackage: String?,
            title: String?,
            widthPx: Int,
            heightPx: Int,
            isAttached: Boolean
        ): String? {
            if (!rootPackage.isNullOrBlank()) return rootPackage
            if (isAttached &&
                windowType == WindowPolicy.TYPE_ACCESSIBILITY_OVERLAY &&
                title == WINDOW_TITLE &&
                widthPx in 0..MAX_SELF_OVERLAY_PX &&
                heightPx in 0..MAX_SELF_OVERLAY_PX
            ) {
                return ReadPolicy.SELF_PACKAGE
            }
            return null
        }
    }
}
