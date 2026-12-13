package com.amnabd.nabdphone

/** Where the bridge is reachable from. LOCAL_ONLY is the default and the fallback for any unknown value. */
enum class NetMode(val key: String) {
    LOCAL_ONLY("local"),
    TAILNET("tailnet"),
    FUNNEL("funnel");

    val external: Boolean get() = this != LOCAL_ONLY

    companion object {
        fun parse(raw: String?): NetMode = entries.firstOrNull { it.key == raw } ?: LOCAL_ONLY

        private val hostnamePattern = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")

        /** Tailscale machine name: lower-case letters, digits and hyphens, no leading/trailing hyphen. */
        fun isValidHostname(name: String): Boolean = hostnamePattern.matches(name)
    }
}
