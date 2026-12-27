package com.amnabd.nabdphone

/** Plain description of a notification, so filtering runs on the JVM. */
data class NotificationModel(
    val key: String,
    val packageName: String?,
    val title: String?,
    val text: String?,
    val canReply: Boolean,
    val postTimeMs: Long
)

data class NotificationView(
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val redacted: Boolean,
    val canReply: Boolean,
    val postTimeMs: Long
)

/**
 * Which notifications may be shown or replied to, and what their text may contain.
 * This app and the sensitive apps are always excluded (the guard switch does not apply here), and text that
 * looks like a one-time code is replaced by a marker.
 */
object NotificationFilter {
    const val MAX_ITEMS = 50
    const val MAX_FIELD = 200
    const val MAX_REPLY = 500
    const val REDACTED_MARKER = "[محجوب]"

    fun allowedPackage(pkg: String?, extras: List<String>): Boolean =
        !pkg.isNullOrBlank() && !ReadPolicy.isSelf(pkg) && !SensitiveApps.isSensitive(pkg, extras)

    fun filter(items: List<NotificationModel>, extras: List<String>): List<NotificationView> =
        items.asSequence()
            .filter { allowedPackage(it.packageName, extras) }
            .map { view(it) }
            .sortedByDescending { it.postTimeMs }
            .take(MAX_ITEMS)
            .toList()

    private fun view(n: NotificationModel): NotificationView {
        val title = OperationLogFormat.clean(n.title, MAX_FIELD)
        val text = OperationLogFormat.clean(n.text, MAX_FIELD * 2)
        val secret = SensitiveTextRedactor.looksLikeSecretMessage(title) || SensitiveTextRedactor.looksLikeSecretMessage(text)
        return NotificationView(
            n.key, n.packageName.orEmpty(),
            if (secret) REDACTED_MARKER else title,
            if (secret) REDACTED_MARKER else text.take(MAX_FIELD),
            secret, n.canReply, n.postTimeMs
        )
    }

    /** Returns the refusal reason for a reply, or null when it may be sent. */
    fun replyRefusal(
        pkg: String?,
        canReply: Boolean,
        text: String?,
        extras: List<String>,
        replyAllowlist: Set<String>? = null
    ): String? = when {
        !allowedPackage(pkg, extras) -> if (pkg != null && ReadPolicy.isSelf(pkg)) "self_app" else "sensitive_app"
        replyAllowlist != null && pkg !in replyAllowlist -> "reply_not_allowlisted"
        !canReply -> "no_reply_action"
        text.isNullOrBlank() || text.length > MAX_REPLY || text.any { it.isISOControl() && it != '\n' } -> "invalid_value"
        else -> null
    }
}