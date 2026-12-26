package com.amnabd.nabdphone

import java.util.Locale

/** Flat, pure view of one on-screen node. Text of sensitive nodes is never copied here. */
data class UiNode(
    val ref: Int,
    val parent: Int,
    val hash: String,
    val className: String?,
    val resourceId: String?,
    val text: String?,
    val description: String?,
    val clickable: Boolean,
    val editable: Boolean,
    val password: Boolean,
    /** Password, or an OTP/PIN/CVV-looking field (see SensitiveTextRedactor). */
    val sensitive: Boolean,
    val scrollable: Boolean,
    val enabled: Boolean,
    val visible: Boolean,
    val left: Int, val top: Int, val right: Int, val bottom: Int
) {
    val id: String get() = "$ref-$hash"
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

data class ScreenSnapshot(
    val packageName: String?,
    val nodes: List<UiNode>,
    val widthPx: Int,
    val heightPx: Int,
    /** True when the screen is laid out right to left (Arabic and similar locales). */
    val rtl: Boolean,
    val revision: Long = 0L,
    val windowId: Int? = null,
    val orientation: Int = 0,
    val rotation: Int = 0
) {
    fun byRef(ref: Int): UiNode? = nodes.getOrNull(ref)?.takeIf { it.ref == ref }

    /**
     * True when [other] has the same window revision, foreground package, window identity,
     * orientation/rotation, display dimensions, and layout direction as this snapshot.
     */
    fun sameWindowState(other: ScreenSnapshot): Boolean =
        revision == other.revision &&
            packageName == other.packageName &&
            windowId == other.windowId &&
            orientation == other.orientation &&
            rotation == other.rotation &&
            widthPx == other.widthPx &&
            heightPx == other.heightPx &&
            rtl == other.rtl
}

/** Identity of a node inside one tree walk: the preorder index plus a short hash that detects a changed screen. */
object NodeRef {
    fun hash(className: String?, viewId: String?, bounds: String): String {
        var h = -0x7ee3623b // FNV-1a 32-bit
        for (c in "${className.orEmpty()}|${viewId.orEmpty()}|$bounds") {
            h = (h xor c.code) * 16777619
        }
        return String.format(Locale.ROOT, "%08x", h).take(6)
    }

    fun id(ref: Int, className: String?, viewId: String?, bounds: String): String = "$ref-${hash(className, viewId, bounds)}"

    /** Returns (ref, hash) or null if [nodeId] is not of the form "<int>-<6 hex>". */
    fun parse(nodeId: String?): Pair<Int, String>? {
        if (nodeId == null || nodeId.length > 20) return null
        val m = Regex("(\\d{1,5})-([0-9a-f]{6})").matchEntire(nodeId) ?: return null
        return m.groupValues[1].toInt() to m.groupValues[2]
    }
}

object SnapshotBuilder {
    /** Walks in the same preorder as [ScreenTreeBuilder], so refs match the node_id values in phone_get_tree. */
    fun flatten(
        root: NodeSource, packageName: String?, widthPx: Int, heightPx: Int, rtl: Boolean
    ): ScreenSnapshot {
        val out = ArrayList<UiNode>()
        walk(root, -1, 0, intArrayOf(0), null, false, out)
        return ScreenSnapshot(packageName, out, widthPx, heightPx, rtl)
    }

    private fun parseBounds(b: String): IntArray {
        val p = b.split(',')
        return IntArray(4) { p.getOrNull(it)?.trim()?.toIntOrNull() ?: 0 }
    }

    private fun walk(
        src: NodeSource, parent: Int, depth: Int, count: IntArray,
        neighborText: String?, inheritedSensitive: Boolean, out: MutableList<UiNode>
    ) {
        check(depth <= ScreenTreeBuilder.MAX_DEPTH && count[0] < ScreenTreeBuilder.MAX_NODES)
        val ref = count[0]++
        val password = src.password
        val sensitiveCtx = !password && (inheritedSensitive || SensitiveTextRedactor.isSensitiveContext(
            src.viewId, src.contentDescription, src.hint, src.labelText, neighborText
        ))
        val sensitive = password || sensitiveCtx
        val b = src.bounds
        val bb = parseBounds(b)
        out.add(
            UiNode(
                ref, parent, NodeRef.hash(src.className, src.viewId, b), src.className, src.viewId,
                if (sensitive) null else src.text, if (sensitive) null else src.contentDescription,
                src.clickable, src.editable, password, sensitive, src.scrollable, src.enabled, src.visibleToUser,
                bb[0], bb[1], bb[2], bb[3]
            )
        )
        var previous: String? = null
        for (i in 0 until src.childCount) {
            val child = src.child(i) ?: continue
            try {
                val raw = child.text ?: child.contentDescription
                walk(child, ref, depth + 1, count, previous, sensitiveCtx, out)
                previous = raw
            } finally {
                child.release()
            }
        }
    }

    /**
     * Finds the node with preorder index [ref] and runs [block] on it while it is still valid.
     * Returns null when there is no such node. [block] gets the node's current hash so the caller can
     * detect that the screen changed since the id was issued.
     */
    fun <T : Any> withNode(root: NodeSource, ref: Int, block: (NodeSource, String) -> T): T? =
        find(root, ref, 0, intArrayOf(0), block)

    private fun <T : Any> find(src: NodeSource, ref: Int, depth: Int, count: IntArray, block: (NodeSource, String) -> T): T? {
        check(depth <= ScreenTreeBuilder.MAX_DEPTH && count[0] < ScreenTreeBuilder.MAX_NODES)
        val mine = count[0]++
        if (mine == ref) return block(src, NodeRef.hash(src.className, src.viewId, src.bounds))
        for (i in 0 until src.childCount) {
            val child = src.child(i) ?: continue
            try {
                find(child, ref, depth + 1, count, block)?.let { return it }
            } finally {
                child.release()
            }
        }
        return null
    }
}

sealed interface Selector {
    data class ById(val nodeId: String) : Selector
    data class ByResourceId(val resourceId: String) : Selector
    data class ByText(val text: String) : Selector
    data class ByDescription(val description: String) : Selector
}

sealed interface Match {
    data class Found(val node: UiNode) : Match
    object NotFound : Match
    /** More than one distinct target matched: the caller must refuse rather than guess. */
    object Ambiguous : Match
    /** The node_id no longer points at the same node. */
    object Stale : Match
}

object NodeMatcher {
    fun norm(s: String?): String = s.orEmpty().trim().lowercase(Locale.ROOT)

    /**
     * Resolves [sel] to exactly one node accepted by [accept]. When [climb] is true a matching node that
     * is not itself accepted is replaced by its nearest accepted ancestor (a label inside a clickable row).
     */
    fun find(s: ScreenSnapshot, sel: Selector, climb: Boolean, accept: (UiNode) -> Boolean): Match {
        if (sel is Selector.ById) {
            val (ref, hash) = NodeRef.parse(sel.nodeId) ?: return Match.NotFound
            val n = s.byRef(ref) ?: return Match.Stale
            if (n.hash != hash) return Match.Stale
            return if (n.visible && n.enabled && accept(n)) Match.Found(n) else Match.NotFound
        }
        val hits = s.nodes.filter { n ->
            n.visible && n.enabled && when (sel) {
                is Selector.ByResourceId -> n.resourceId == sel.resourceId
                is Selector.ByText -> n.text != null && norm(n.text) == norm(sel.text)
                is Selector.ByDescription -> n.description != null && norm(n.description) == norm(sel.description)
                is Selector.ById -> false
            }
        }
        val targets = LinkedHashMap<Int, UiNode>()
        for (h in hits) {
            var cur: UiNode? = h
            var guard = 0
            while (cur != null && !(cur.visible && cur.enabled && accept(cur))) {
                cur = if (climb && cur.parent >= 0 && guard++ < 100) s.byRef(cur.parent) else null
            }
            if (cur != null) targets[cur.ref] = cur
        }
        return when (targets.size) {
            0 -> Match.NotFound
            1 -> Match.Found(targets.values.first())
            else -> Match.Ambiguous
        }
    }
}

enum class ScrollDirection { UP, DOWN, LEFT, RIGHT;
    companion object { fun parse(s: String?): ScrollDirection? = values().firstOrNull { it.name.equals(s, ignoreCase = true) } }
}

/**
 * Everything the control tools and the command executor need from the device. The Android service
 * implements it; tests use a fake. Every method returns a refusal reason (null means success)
 * or a plain Boolean, never throws for expected failures.
 */
interface ControlDriver {
    /** Current screen of the foreground app, or null when it cannot be read. */
    fun snapshot(): ScreenSnapshot?
    /** ACTION_CLICK first; the gesture fallback is used by the Android implementation only when the action fails. */
    fun click(node: UiNode): String?
    fun clickAt(xPx: Int, yPx: Int): String?
    fun setText(node: UiNode, text: String): String?
    fun scroll(node: UiNode?, direction: ScrollDirection): String?
    fun globalAction(action: String): String?
    fun launchApp(packageName: String): String?
    fun openUrl(url: String): String?
    fun installedVersionCode(packageName: String): Long?
    fun sleep(ms: Long)
    /** Best-effort cancellation of an in-flight gesture (e.g. when the user touches the screen). */
    fun cancelGesture() {}
}