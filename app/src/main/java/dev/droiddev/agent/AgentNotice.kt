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
    internal const val ACTION_OPEN = "dev.droiddev.agent.OPEN"
    internal const val ACTION_ALLOW = "dev.droiddev.agent.ALLOW"
    internal const val ACTION_DENY = "dev.droiddev.agent.DENY"
    internal const val EXTRA_APPROVAL = "approval"
    internal const val EXTRA_CHAT = "chat"
    internal const val KEY_TEXT = "text"

    /** Set by the chat screen while it is visible. */
    @Volatile var chatOnScreen = 0

    enum class Kind { DONE, FAILED, QUESTION, APPROVAL }

    /** Each chat has its own notification, so replies from two working chats do not replace each other. */
    private fun id(chat: String?) = NOTIFICATION_ID + ((chat ?: "").hashCode() and 0xffff)

    fun post(context: Context, run: AgentHost.Run, kind: Kind, text: String) {
        if (run === AgentHost.current && onScreen()) return
        val chat = run.chat
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, context.getString(R.string.agent_done_channel), NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(context, id(chat),
            Intent(context, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                .setAction(ACTION_OPEN).putExtra(EXTRA_CHAT, chat),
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
            .setSubText(chatTitle(run))
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
        if (kind == Kind.APPROVAL) {
            val approval = run.approvals.firstOrNull()?.id
            if (approval != null) {
                builder.addAction(Notification.Action.Builder(null, context.getString(R.string.agent_allow), action(context, ACTION_ALLOW, approval, chat, 1)).build())
                builder.addAction(Notification.Action.Builder(null, context.getString(R.string.agent_deny), action(context, ACTION_DENY, approval, chat, 2)).build())
            }
        } else {
            val reply = PendingIntent.getBroadcast(context, id(chat) * 4 + 3,
                Intent(context, AgentNoticeReceiver::class.java).setAction(ACTION_REPLY).putExtra(EXTRA_CHAT, chat),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(Notification.Action.Builder(null, context.getString(R.string.agent_reply), reply)
                .addRemoteInput(RemoteInput.Builder(KEY_TEXT).setLabel(context.getString(R.string.agent_reply_hint)).build())
                .setAllowGeneratedReplies(false)
                .build())
        }
        runCatching { manager.notify(id(chat), builder.build()) }
    }

    /** The chat's first message, so two chats' notifications can be told apart. */
    private fun chatTitle(run: AgentHost.Run): String? =
        (run.entries.firstOrNull { it is AgentHost.Entry.Asked } as? AgentHost.Entry.Asked)?.text?.let { firstLine(it).take(60) }

    private fun action(context: Context, action: String, approval: String, chat: String?, slot: Int) = PendingIntent.getBroadcast(context, id(chat) * 4 + slot,
        Intent(context, AgentNoticeReceiver::class.java).setAction(action).putExtra(EXTRA_APPROVAL, approval).putExtra(EXTRA_CHAT, chat),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun clear(context: Context, chat: String?) {
        context.getSystemService(NotificationManager::class.java)?.cancel(id(chat))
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
        val chat = intent.getStringExtra(AgentNotice.EXTRA_CHAT)
        when (intent.action) {
            AgentNotice.ACTION_ALLOW, AgentNotice.ACTION_DENY -> {
                AgentHost.approval(intent.getStringExtra(AgentNotice.EXTRA_APPROVAL))
                    ?.let { AgentHost.answer(app, it, intent.action == AgentNotice.ACTION_ALLOW) }
                AgentNotice.clear(app, chat)
            }
            AgentNotice.ACTION_REPLY -> {
                val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(AgentNotice.KEY_TEXT)?.toString()?.trim()
                AgentNotice.clear(app, chat)
                if (!text.isNullOrEmpty()) AgentHost.sendTo(app, chat, text)
            }
        }
    }
}
