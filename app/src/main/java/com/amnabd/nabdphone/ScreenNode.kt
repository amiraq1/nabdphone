package com.amnabd.nabdphone

data class ScreenNode(
    val className: String?,
    val text: String?,
    val contentDescription: String?,
    val bounds: String,
    val clickable: Boolean,
    val editable: Boolean,
    val focused: Boolean,
    val password: Boolean,
    val children: List<ScreenNode> = emptyList(),
    /** True when text/contentDescription were withheld because the field looks like an OTP/PIN/CVV field. */
    val redacted: Boolean = false,
    /** Id accepted by phone_click / phone_type / phone_scroll (see NodeRef); null when not built from a live tree. */
    val nodeId: String? = null
)

/** What the tree builder needs from a node. The Android service adapts AccessibilityNodeInfo to this. */
interface NodeSource {
    val className: String?
    val viewId: String?
    val text: String?
    val contentDescription: String?
    val hint: String?
    /** Text of the label this node is attached to (labeledBy), if any. */
    val labelText: String?
    val bounds: String
    val visibleToUser: Boolean
    val clickable: Boolean
    val editable: Boolean
    val focused: Boolean
    val password: Boolean
    val childCount: Int
    fun child(index: Int): NodeSource?
    val scrollable: Boolean get() = false
    val enabled: Boolean get() = true
    /** Actions used by the control tools. The pure default refuses; the Android adapter performs them. */
    fun performClick(): Boolean = false
    fun performSetText(text: String): Boolean = false
    fun performScroll(forward: Boolean): Boolean = false
    /** Called after the node (and its subtree) was read; Android recycles the node here. */
    fun release() {}
}

object ScreenTreeBuilder {
    const val MAX_DEPTH = 80
    const val MAX_NODES = 2000

    /**
     * Builds the tree. Invisible leaves are dropped; an invisible container is kept only when it has
     * visible descendants (its own text is then withheld). Throws when limits are exceeded, so the
     * caller refuses instead of returning an incomplete tree.
     * [neighborText] is the text of the previous sibling, used to spot "Verification code" labels.
     */
    fun build(
        src: NodeSource, depth: Int = 0, count: IntArray = intArrayOf(0),
        neighborText: String? = null, inheritedSensitive: Boolean = false
    ): ScreenNode? {
        check(depth <= MAX_DEPTH && count[0] < MAX_NODES)
        val ref = count[0]++
        val password = src.password
        // A sensitive container (e.g. "otp_container" holding one box per digit) covers its descendants.
        val redacted = !password && (inheritedSensitive || SensitiveTextRedactor.isSensitiveContext(
            src.viewId, src.contentDescription, src.hint, src.labelText, neighborText
        ))
        val children = ArrayList<ScreenNode>()
        var previous: String? = null
        for (i in 0 until src.childCount) {
            val child = src.child(i) ?: continue
            try {
                val rawText = child.text ?: child.contentDescription
                build(child, depth + 1, count, previous, redacted)?.let { children.add(it) }
                previous = rawText
            } finally {
                child.release()
            }
        }
        if (!src.visibleToUser && children.isEmpty()) return null
        val withhold = password || redacted || !src.visibleToUser
        return ScreenNode(
            src.className,
            if (withhold) null else src.text,
            if (withhold) null else src.contentDescription,
            src.bounds, src.clickable, src.editable, src.focused, password, children, redacted,
            NodeRef.id(ref, src.className, src.viewId, src.bounds)
        )
    }
}

object ScreenTreeSerializer {
    fun toJson(node: ScreenNode?): String {
        if (node == null) return "null"
        val sb = StringBuilder()
        sb.append("{")
        sb.append("\"class\":").append(jsonString(node.className))
        val textOut = if (node.password || node.redacted) null else node.text
        sb.append(",\"text\":").append(jsonString(textOut))
        val descOut = if (node.password || node.redacted) null else node.contentDescription
        sb.append(",\"contentDescription\":").append(jsonString(descOut))
        sb.append(",\"bounds\":").append(jsonString(node.bounds))
        sb.append(",\"clickable\":").append(node.clickable)
        sb.append(",\"editable\":").append(node.editable)
        sb.append(",\"focused\":").append(node.focused)
        sb.append(",\"password\":").append(node.password)
        node.nodeId?.let { sb.append(",\"node_id\":").append(jsonString(it)) }
        if (node.redacted) sb.append(",\"redacted\":true")
        sb.append(",\"children\":[")
        node.children.forEachIndexed { i, c ->
            if (i > 0) sb.append(",")
            sb.append(toJson(c))
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun jsonString(v: String?): String =
        if (v == null) "null" else "\"" + escapeJson(v) + "\""

    private fun escapeJson(s: String): String {
        val sb = StringBuilder()
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> {
                    if (c.code < 0x20) sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
                }
            }
        }
        return sb.toString()
    }
}