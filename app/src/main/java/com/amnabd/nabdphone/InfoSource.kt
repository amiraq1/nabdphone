package com.amnabd.nabdphone

import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo

/** Adapts a live node to [NodeSource]; the builders release (recycle) the children they fetched. */
internal class InfoSource(private val info: AccessibilityNodeInfo) : NodeSource {
    override val className get() = info.className?.toString()
    override val viewId get() = info.viewIdResourceName
    override val text get() = info.text?.toString()
    override val contentDescription get() = info.contentDescription?.toString()
    override val hint: String?
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) info.hintText?.toString() else null
    override val labelText: String?
        get() = try {
            info.labeledBy?.let { l -> try { l.text?.toString() } finally { l.recycle() } }
        } catch (_: Exception) { null }
    override val bounds: String
        get() = Rect().also { info.getBoundsInScreen(it) }.let { "${it.left},${it.top},${it.right},${it.bottom}" }
    override val visibleToUser get() = info.isVisibleToUser
    override val clickable get() = info.isClickable
    override val editable get() = info.isEditable
    override val focused get() = info.isFocused
    override val password get() = info.isPassword
    override val scrollable get() = info.isScrollable
    override val enabled get() = info.isEnabled
    override val childCount get() = info.childCount
    override fun child(index: Int): NodeSource? = info.getChild(index)?.let { InfoSource(it) }
    override fun release() { @Suppress("DEPRECATION") info.recycle() }

    override fun performClick(): Boolean = info.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    override fun performSetText(text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return info.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
    override fun performScroll(forward: Boolean): Boolean = info.performAction(
        if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
    )
}