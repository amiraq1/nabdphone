package com.amnabd.nabdphone

/** Scope validation. phone:read is the base scope; phone:control (phase 4) is granted only on explicit consent. */
object Scope {
    const val READ = "phone:read"
    const val CONTROL = "phone:control"
    val ALLOWED = setOf(READ, CONTROL)

    /** Returns null if acceptable, else error code. */
    fun validate(requested: Collection<String>): String? {
        if (requested.isEmpty()) return "invalid_scope"
        for (s in requested) if (s !in ALLOWED) return "invalid_scope"
        return null
    }
    /** Every token carries phone:read (it is what authenticates /mcp); control is added on top of it. */
    fun withRead(requested: List<String>): List<String> = (requested + READ).distinct()

    fun containsControl(requested: Collection<String>): Boolean = requested.contains(CONTROL)

    /** Splits a space-separated OAuth scope string; blank/null yields an empty list. */
    fun parse(raw: String?): List<String> =
        raw.orEmpty().split(Regex("\\s+")).filter { it.isNotBlank() }
}