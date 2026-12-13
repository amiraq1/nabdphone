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
    val children: List<ScreenNode> = emptyList()
)

object ScreenTreeSerializer {
    fun toJson(node: ScreenNode?, redactPasswords: Boolean = true): String {
        if (node == null) return "null"
        val sb = StringBuilder()
        sb.append("{")
        sb.append("\"class\":").append(jsonString(node.className))
        val textOut = if (redactPasswords && node.password) null else node.text
        sb.append(",\"text\":").append(jsonString(textOut))
        sb.append(",\"contentDescription\":").append(jsonString(node.contentDescription))
        sb.append(",\"bounds\":").append(jsonString(node.bounds))
        sb.append(",\"clickable\":").append(node.clickable)
        sb.append(",\"editable\":").append(node.editable)
        sb.append(",\"focused\":").append(node.focused)
        sb.append(",\"password\":").append(node.password)
        sb.append(",\"children\":[")
        node.children.forEachIndexed { i, c ->
            if (i > 0) sb.append(",")
            sb.append(toJson(c, redactPasswords))
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun jsonString(v: String?): String =
        if (v == null) "null" else "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
}