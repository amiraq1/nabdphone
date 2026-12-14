package com.amnabd.nabdphone

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService

/**
 * Opt-in: Android only binds this service after the person enables it under notification access in system settings.
 * Notification text and replies are never written to OperationLog.
 */
class NotificationBridgeService : NotificationListenerService() {
    companion object {
        @Volatile var instance: NotificationBridgeService? = null
            private set
    }

    override fun onListenerConnected() { instance = this }
    override fun onListenerDisconnected() { if (instance === this) instance = null }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    private fun replyAction(n: Notification): Notification.Action? =
        n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }

    fun models(): List<NotificationModel> = try {
        activeNotifications.orEmpty().map { sbn ->
            val e = sbn.notification.extras
            NotificationModel(
                sbn.key, sbn.packageName,
                e.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                e.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
                replyAction(sbn.notification) != null, sbn.postTime
            )
        }
    } catch (_: Exception) { emptyList() }

    /** Sends [text] through the notification's reply action. The caller has already checked policy and approval. */
    fun reply(key: String, text: String): String? {
        val sbn = try { activeNotifications.orEmpty().firstOrNull { it.key == key } } catch (_: Exception) { null }
            ?: return "notification_not_found"
        val action = replyAction(sbn.notification) ?: return "no_reply_action"
        val input = action.remoteInputs.first { it.allowFreeFormInput }
        val fill = Intent()
        val results = Bundle().apply { putCharSequence(input.resultKey, text) }
        RemoteInput.addResultsToIntent(action.remoteInputs, fill, results)
        return try { action.actionIntent.send(this, 0, fill); null }
        catch (_: PendingIntent.CanceledException) { "notification_not_found" }
    }
}