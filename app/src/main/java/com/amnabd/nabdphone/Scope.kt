package com.amnabd.nabdphone

/** Scope validation. Only phone:read allowed in Phase 2. */
object Scope {
    const val READ = "phone:read"
    const val CONTROL = "phone:control"
    val ALLOWED = setOf(READ)

    /** Returns null if acceptable, else error code. */
    fun validate(requested: Collection<String>): String? {
        if (requested.isEmpty()) return "invalid_scope"
        for (s in requested) if (s !in ALLOWED) return "invalid_scope"
        return null
    }
    fun containsControl(requested: Collection<String>): Boolean = requested.contains(CONTROL)

    /** Splits a space-separated OAuth scope string; blank/null yields an empty list. */
    fun parse(raw: String?): List<String> =
        raw.orEmpty().split(Regex("\\s+")).filter { it.isNotBlank() }
}