package com.amnabd.nabdphone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Path
import android.net.Uri
import android.view.View

/** Performs control actions through the accessibility service. Expected failures come back as reason strings. */
internal class AndroidControlDriver(
    private val service: PhoneAccessibilityService,
    private val orb: PulseOrbSink = PulseOrbSink.NONE
) : ControlDriver {

    /** Stop epoch at driver creation (one driver per tool call): a stop after this refuses gestures. */
    private val entryEpoch = service.stopEpochTracker.current()

    override fun wakeSeq(): Long = service.screenWakeSignal.currentSeq()

    override fun awaitWake(
        afterSeq: Long,
        timeoutMs: Long,
        stopEpochTracker: ControlStopEpoch?,
        entryEpoch: Long?
    ): Boolean = service.screenWakeSignal.awaitWake(afterSeq, timeoutMs, stopEpochTracker, entryEpoch)

    override fun windowSnapshot(): ScreenSnapshot? {
        val revBefore = service.currentRevision()
        val root = service.rootNode() ?: return null
        return try {
            val dm = service.resources.displayMetrics
            val cfg = service.resources.configuration
            val rtl = cfg.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val windowId = root.windowId.takeIf { it >= 0 }
            val orientation = cfg.orientation
            val rotation = service.currentRotation()
            val pkg = root.packageName?.toString()
            val revAfter = service.currentRevision()
            if (revAfter != revBefore) return null
            ScreenSnapshot(
                packageName = pkg,
                nodes = emptyList(),
                widthPx = dm.widthPixels,
                heightPx = dm.heightPixels,
                rtl = rtl,
                revision = revAfter,
                windowId = windowId,
                orientation = orientation,
                rotation = rotation
            )
        } finally {
            @Suppress("DEPRECATION") root.recycle()
        }
    }

    override fun snapshot(): ScreenSnapshot? {
        val revBefore = service.currentRevision()
        val root = service.rootNode() ?: return null
        return try {
            val dm = service.resources.displayMetrics
            val cfg = service.resources.configuration
            val rtl = cfg.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val windowId = root.windowId.takeIf { it >= 0 }
            val orientation = cfg.orientation
            val rotation = service.currentRotation()
            val snap = SnapshotBuilder.flatten(
                InfoSource(root), root.packageName?.toString(), dm.widthPixels, dm.heightPixels, rtl
            )
            val revAfter = service.currentRevision()
            if (revAfter != revBefore) return null
            snap.copy(
                revision = revAfter,
                windowId = windowId,
                orientation = orientation,
                rotation = rotation
            )
        } catch (_: IllegalStateException) {
            null // tree larger than the limits: refuse rather than act on a partial view
        } finally {
            @Suppress("DEPRECATION") root.recycle()
        }
    }

    /** Runs [block] on the live node for [node], or returns "stale_node" if it is gone or no longer the same. */
    private fun onNode(node: UiNode, block: (NodeSource) -> Boolean): String? {
        val root = service.rootNode() ?: return "unknown_foreground"
        return try {
            val r = SnapshotBuilder.withNode(InfoSource(root), node.ref) { src, hash ->
                if (hash != node.hash) "stale_node" else if (block(src)) "" else "action_failed"
            }
            when (r) { null -> "stale_node"; "" -> null; else -> r }
        } catch (_: IllegalStateException) {
            "tree_too_large"
        } finally {
            @Suppress("DEPRECATION") root.recycle()
        }
    }

    private fun notifyTap(x: Int, y: Int) {
        try { orb.onTap(x, y) } catch (_: Exception) { /* animation must never affect the action */ }
    }

    private fun notifyType(x: Int, y: Int) {
        try { orb.onType(x, y) } catch (_: Exception) { }
    }

    private fun notifyScroll(direction: ScrollDirection, x: Int?, y: Int?) {
        try { orb.onScroll(direction, x, y) } catch (_: Exception) { }
    }

    private fun notifyOpenApp() {
        try { orb.onOpenApp() } catch (_: Exception) { }
    }

    private fun notifyWait(ms: Long) {
        try { orb.onWait(ms) } catch (_: Exception) { }
    }

    override fun click(node: UiNode): String? {
        val r = onNode(node) { it.performClick() }
        if (r != "action_failed") {
            if (r == null) notifyTap(node.centerX, node.centerY)
            return r
        }
        // ACTION_CLICK refused by the node: tap its centre with a gesture instead.
        return clickAt(node.centerX, node.centerY)
    }

    override fun clickAt(xPx: Int, yPx: Int): String? {
        notifyTap(xPx, yPx)
        val path = Path().apply { moveTo(xPx.toFloat(), yPx.toFloat()) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 50)).build()
        return if (service.dispatch(g, entryEpoch)) null else "gesture_failed"
    }

    override fun setText(node: UiNode, text: String): String? {
        val r = onNode(node) { it.performSetText(text) }
        if (r == null) notifyType(node.centerX, node.centerY)
        return r
    }

    override fun scroll(node: UiNode?, direction: ScrollDirection): String? {
        val forward = direction == ScrollDirection.DOWN || direction == ScrollDirection.RIGHT
        if (node != null) {
            val r = onNode(node) { it.performScroll(forward) }
            if (r == null) {
                notifyScroll(direction, node.centerX, node.centerY)
                return null
            }
            if (r != "action_failed") return r
        }
        return swipe(direction, node?.centerX, node?.centerY)
    }

    /** Fallback swipe over the middle of the screen. Direction names the way the content moves, as for ACTION_SCROLL. */
    private fun swipe(direction: ScrollDirection, targetX: Int?, targetY: Int?): String? {
        notifyScroll(direction, targetX, targetY)
        val dm = service.resources.displayMetrics
        val w = dm.widthPixels.toFloat(); val h = dm.heightPixels.toFloat()
        val path = Path()
        when (direction) {
            ScrollDirection.DOWN -> { path.moveTo(w / 2, h * 0.7f); path.lineTo(w / 2, h * 0.3f) }
            ScrollDirection.UP -> { path.moveTo(w / 2, h * 0.3f); path.lineTo(w / 2, h * 0.7f) }
            ScrollDirection.RIGHT -> { path.moveTo(w * 0.7f, h / 2); path.lineTo(w * 0.3f, h / 2) }
            ScrollDirection.LEFT -> { path.moveTo(w * 0.3f, h / 2); path.lineTo(w * 0.7f, h / 2) }
        }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 300)).build()
        return if (service.dispatch(g, entryEpoch)) null else "gesture_failed"
    }

    override fun globalAction(action: String): String? {
        val id = when (action) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> return "action_not_allowed"
        }
        return if (service.performGlobalAction(id)) null else "action_failed"
    }

    override fun launchApp(packageName: String): String? {
        val intent = service.packageManager.getLaunchIntentForPackage(packageName) ?: return "unknown_package"
        return try {
            service.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            notifyOpenApp()
            null
        } catch (_: Exception) { "launch_failed" }
    }

    override fun openUrl(url: String): String? {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try { service.startActivity(intent); null }
        catch (_: ActivityNotFoundException) { "no_handler" }
        catch (_: Exception) { "launch_failed" }
    }

    override fun installedVersionCode(packageName: String): Long? = try {
        service.packageManager.getPackageInfo(packageName, 0).longVersionCode
    } catch (_: Exception) { null }

    override fun sleep(ms: Long) {
        notifyWait(ms)
        try { Thread.sleep(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    override fun cancelGesture() {
        service.cancelActiveGesture()
    }
}