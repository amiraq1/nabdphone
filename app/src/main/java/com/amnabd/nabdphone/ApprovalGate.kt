package com.amnabd.nabdphone

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/**
 * On-device human approval. The queue lives in this process; the only ways to decide a request are the
 * notification buttons (ApprovalReceiver, not exported) and the dialog in MainActivity. No MCP argument reaches them.
 */
object ApprovalGate {
    val queue = ApprovalQueue({ System.currentTimeMillis() }, ttlMs = 60_000, maxPending = 1)

    const val CHANNEL = "approvals"
    const val ACTION_APPROVE = "com.amnabd.nabdphone.APPROVE"
    const val ACTION_DENY = "com.amnabd.nabdphone.DENY"
    const val EXTRA_ID = "request_id"
    private const val NOTIF_BASE = 4200

    /** Blocks up to 60 s. Returns null when the person approved, otherwise the refusal reason. */
    fun request(
        ctx: Context, clientName: String, tool: String, targetApp: String, summary: String,
        shouldCancel: () -> Boolean
    ): String? {
        val req = when (val s = queue.submit(clientName, tool, targetApp, summary)) {
            is Submit.Flood -> return "approval_flood"
            is Submit.Queued -> s.request
        }
        post(ctx.applicationContext, req)
        val outcome = queue.await(req.requestId, shouldCancel)
        cancelNotification(ctx.applicationContext, req.requestId)
        return outcome.reason
    }

    private fun notifId(requestId: String) = NOTIF_BASE + (requestId.hashCode() and 0xff)

    private fun post(ctx: Context, req: ApprovalRequest) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, ctx.getString(R.string.approval_channel), NotificationManager.IMPORTANCE_HIGH)
        )
        fun action(name: String, code: Int): PendingIntent = PendingIntent.getBroadcast(
            ctx, notifId(req.requestId) * 4 + code,
            Intent(ctx, ApprovalReceiver::class.java).setAction(name).putExtra(EXTRA_ID, req.requestId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = ctx.getString(R.string.approval_text, req.clientName, req.summary)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(ctx.getString(R.string.approval_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(open)
            .setTimeoutAfter(60_000)
            .setAutoCancel(true)
            .addAction(0, ctx.getString(R.string.approval_approve), action(ACTION_APPROVE, 1))
            .addAction(0, ctx.getString(R.string.approval_deny), action(ACTION_DENY, 2))
            .build()
        try { nm.notify(notifId(req.requestId), n) } catch (_: SecurityException) { /* the dialog in the app still works */ }
    }

    fun cancelNotification(ctx: Context, requestId: String) {
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(notifId(requestId))
    }
}

/** Receives the "approve"/"deny" buttons. Not exported: only the PendingIntents this app created can reach it. */
class ApprovalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(ApprovalGate.EXTRA_ID) ?: return
        when (intent.action) {
            ApprovalGate.ACTION_APPROVE -> ApprovalGate.queue.decide(id, true)
            ApprovalGate.ACTION_DENY -> ApprovalGate.queue.decide(id, false)
            else -> return
        }
        ApprovalGate.cancelNotification(context, id)
    }
}