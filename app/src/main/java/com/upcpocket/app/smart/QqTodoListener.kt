package com.upcpocket.app.smart

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.upcpocket.app.core.AppGraph
import com.upcpocket.app.todo.SmartTodoItem
import com.upcpocket.app.todo.TodoCategory
import com.upcpocket.app.todo.TodoSource
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

/** Derives an actionable label from a QQ chat alert without storing message bodies. */
class QqTodoListener : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn?.packageName != "com.tencent.mobileqq" || sbn.user != android.os.Process.myUserHandle()) return
        val n = sbn.notification
        if (sbn.isOngoing || n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val item = runCatching { chatItem(sbn) }.getOrNull() ?: return
        scope.launch {
            try {
                AppGraph.todoStoreOrNull?.importItems(null, TodoSource.QQ, item.chat, listOf(item.todo))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failing local import must not log private notification content.
            }
        }
    }

    private fun chatItem(sbn: StatusBarNotification): QqChatAction? {
        val n = sbn.notification
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        val isConversation = Ranking().let { ranking ->
            currentRanking.getRanking(sbn.key, ranking) && ranking.isConversation
        }
        val last = style?.messages?.lastOrNull()
        val title = (style?.conversationTitle ?: last?.person?.name ?: n.extras.getCharSequence(Notification.EXTRA_TITLE))
        val at = last?.timestamp?.takeIf { it > 0 } ?: n.`when`.takeIf { it > 0 } ?: sbn.postTime
        return qqChatAction(n.category == Notification.CATEGORY_MESSAGE || style != null || isConversation,
            title?.toString(), (last?.text ?: n.extras.getCharSequence(Notification.EXTRA_TEXT))?.toString(), n.shortcutId, at)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

internal data class QqChatAction(val chat: String, val todo: SmartTodoItem)

internal fun qqChatAction(chatNotification: Boolean, title: String?, text: String?, shortcut: String?, at: Long): QqChatAction? {
    if (!chatNotification) return null
    val label = title?.lineSequence()?.firstOrNull()?.trim()?.take(80).orEmpty()
    if (label.isBlank() || label in setOf("QQ", "QQ通知", "系统通知", "系统消息", "QQ团队", "服务通知", "订阅号消息")) return null
    val body = text?.trim().orEmpty()
    if (body.isEmpty() || body in setOf("你收到了一条新消息", "你收到一条新消息", "你收到了一条消息")) return null
    val chat = UUID.nameUUIDFromBytes((shortcut ?: label).toByteArray()).toString()
    val fingerprint = UUID.nameUUIDFromBytes("$chat\u0000$at\u0000$body".toByteArray()).toString()
    return QqChatAction(chat, SmartTodoItem("$at:$fingerprint", TodoCategory.REPLY, "回复 $label"))
}
