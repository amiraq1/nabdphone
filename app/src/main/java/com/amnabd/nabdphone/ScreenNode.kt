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
    ): ScreenNode? = buildWithRaw(src, depth, count, neighborText, inheritedSensitive).first

    private fun buildWithRaw(
        src: NodeSource, depth: Int, count: IntArray,
        neighborText: String?, inheritedSensitive: Boolean
    ): Pair<ScreenNode?, String?> {
        check(depth <= MAX_DEPTH && count[0] < MAX_NODES)
        val ref = count[0]++
        val password = src.password
        val viewId = src.viewId
        val contentDesc = src.contentDescription
        val text = src.text
        // A sensitive container (e.g. "otp_container" holding one box per digit) covers its descendants.
        val redacted = !password && (inheritedSensitive || SensitiveTextRedactor.isSensitiveContext(
            viewId, contentDesc, src.hint, src.labelText, neighborText
        ))
        val childCount = src.childCount
        val children = if (childCount > 0) ArrayList<ScreenNode>(childCount) else emptyList()
        var previous: String? = null
        for (i in 0 until childCount) {
            val child = src.child(i) ?: continue
            try {
                val (built, childRaw) = buildWithRaw(child, depth + 1, count, previous, redacted)
                if (built != null) (children as ArrayList<ScreenNode>).add(built)
                previous = childRaw
            } finally {
                child.release()
            }
        }
        val visible = src.visibleToUser
        val rawSelf = text ?: contentDesc
        if (!visible && children.isEmpty()) return null to rawSelf
        val withhold = password || redacted || !visible
        val className = src.className
        val bounds = src.bounds
        return ScreenNode(
            className,
            if (withhold) null else text,
            if (withhold) null else contentDesc,
            bounds, src.clickable, src.editable, src.focused, password, children, redacted,
            NodeRef.id(ref, className, viewId, bounds)
        ) to rawSelf
    }
}

object ScreenTreeSerializer {
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun toJson(node: ScreenNode?): String {
        if (node == null) return "null"
        val sb = StringBuilder(4096)
        appendNodeJson(sb, node)
        return sb.toString()
    }

    private fun appendNodeJson(sb: StringBuilder, node: ScreenNode) {
        sb.append("{\"class\":")
        appendJsonString(sb, node.className)
        val withhold = node.password || node.redacted
        sb.append(",\"text\":")
        appendJsonString(sb, if (withhold) null else node.text)
        sb.append(",\"contentDescription\":")
        appendJsonString(sb, if (withhold) null else node.contentDescription)
        sb.append(",\"bounds\":")
        appendJsonString(sb, node.bounds)
        sb.append(",\"clickable\":").append(node.clickable)
        sb.append(",\"editable\":").append(node.editable)
        sb.append(",\"focused\":").append(node.focused)
        sb.append(",\"password\":").append(node.password)
        node.nodeId?.let {
            sb.append(",\"node_id\":")
            appendJsonString(sb, it)
        }
        if (node.redacted) sb.append(",\"redacted\":true")
        sb.append(",\"children\":[")
        for (i in 0 until node.children.size) {
            if (i > 0) sb.append(',')
            appendNodeJson(sb, node.children[i])
        }
        sb.append("]}")
    }

    private fun appendJsonString(sb: StringBuilder, v: String?) {
        if (v == null) {
            sb.append("null")
            return
        }
        sb.append('"')
        for (i in 0 until v.length) {
            when (val c = v[i]) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> {
                    if (c.code < 0x20) {
                        val code = c.code
                        sb.append("\\u00")
                        sb.append(HEX_CHARS[(code ushr 4) and 0x0F])
                        sb.append(HEX_CHARS[code and 0x0F])
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
        sb.append('"')
    }
}