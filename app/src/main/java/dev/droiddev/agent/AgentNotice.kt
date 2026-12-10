package dev.droiddev.agent

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.droiddev.MainActivity
import dev.droiddev.R

/** Tells the user a turn has ended when nothing on screen already does, with a way to answer from the notification. */
internal object AgentNotice {
    private const val CHANNEL_ID = "agent_done"
    private const val NOTIFICATION_ID = 4108
    internal const val ACTION_REPLY = "dev.droiddev.agent.REPLY"
    internal const val ACTION_ALLOW = "dev.droiddev.agent.ALLOW"
    internal const val ACTION_DENY = "dev.droiddev.agent.DENY"
    internal const val EXTRA_APPROVAL = "approval"
    internal const val KEY_TEXT = "text"

    /** Set by the chat screen while it is visible. */
    @Volatile var chatOnScreen = 0

    enum class Kind { DONE, FAILED, QUESTION, APPROVAL }

    fun post(context: Context, kind: Kind, text: String) {
        if (onScreen()) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, context.getString(R.string.agent_done_channel), NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(context, 2,
            Intent(context, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val title = context.getString(when (kind) {
            Kind.DONE -> R.string.agent_done
            Kind.FAILED -> R.string.agent_done_failed
            Kind.QUESTION -> R.string.agent_done_question
            Kind.APPROVAL -> R.string.agent_done_approval
        })
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_agent)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
        if (kind == Kind.APPROVAL) {
            val id = AgentHost.approvals.firstOrNull()?.id
            if (id != null) {
                builder.addAction(Notification.Action.Builder(null, context.getString(R.string.agent_allow), action(context, ACTION_ALLOW, id, 3)).build())
                builder.addAction(Notification.Action.Builder(null, context.getString(R.string.agent_deny), action(context, ACTION_DENY, id, 4)).build())
            }
        } else {
            val reply = PendingIntent.getBroadcast(context, 5, Intent(context, AgentNoticeReceiver::class.java).setAction(ACTION_REPLY),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(Notification.Action.Builder(null, context.getString(R.string.agent_reply), reply)
                .addRemoteInput(RemoteInput.Builder(KEY_TEXT).setLabel(context.getString(R.string.agent_reply_hint)).build())
                .setAllowGeneratedReplies(false)
                .build())
        }
        runCatching { manager.notify(NOTIFICATION_ID, builder.build()) }
    }

    private fun action(context: Context, action: String, approval: String, request: Int) = PendingIntent.getBroadcast(context, request,
        Intent(context, AgentNoticeReceiver::class.java).setAction(action).putExtra(EXTRA_APPROVAL, approval),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun clear(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    private fun onScreen(): Boolean {
        val state = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }
        return chatOnScreen > 0 && state.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }
}

/** Answers from the notification: allow or deny a tool call, or send a reply. */
class AgentNoticeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        AgentHost.refresh(app)
        when (intent.action) {
            AgentNotice.ACTION_ALLOW, AgentNotice.ACTION_DENY -> {
                val id = intent.getStringExtra(AgentNotice.EXTRA_APPROVAL)
                val approval = AgentHost.approvals.firstOrNull { it.id == id } ?: return AgentNotice.clear(app)
                AgentHost.answer(app, approval, intent.action == AgentNotice.ACTION_ALLOW)
                AgentNotice.clear(app)
            }
            AgentNotice.ACTION_REPLY -> {
                val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(AgentNotice.KEY_TEXT)?.toString()?.trim()
                AgentNotice.clear(app)
                if (!text.isNullOrEmpty()) AgentHost.send(app, text)
            }
        }
    }
}
