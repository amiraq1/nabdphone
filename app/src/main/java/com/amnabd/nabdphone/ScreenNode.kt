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
        val descOut = if (redactPasswords && node.password) null else node.contentDescription
        sb.append(",\"contentDescription\":").append(jsonString(descOut))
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
                '\f' -> sb.append("\\f")
                else -> {
                    if (c.isControl()) sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
                }
            }
        }
        return sb.toString()
    }
}