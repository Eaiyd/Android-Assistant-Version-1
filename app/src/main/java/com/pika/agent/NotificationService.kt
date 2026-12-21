package com.pika.agent

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

data class IncomingMessage(
    val key: String,
    val packageName: String,
    val sender: String,
    val text: String,
    val timestampMs: Long,
    val hasInlineReply: Boolean
)

class NotificationService : NotificationListenerService() {

    private data class ReplyHandle(
        val action: Notification.Action,
        val remoteInput: RemoteInput
    )

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        Log.d(TAG, "NotificationService connected")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (instance === this) {
            instance = null
        }
        Log.d(TAG, "NotificationService disconnected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val statusBar = sbn ?: return
        val pkg = statusBar.packageName ?: return
        if (pkg == packageName || !isMessagingOrInteresting(pkg, statusBar.notification)) return

        val extras = statusBar.notification.extras ?: return
        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().trim()
        if (sender.isEmpty() && text.isEmpty()) return

        val replyHandle = findReplyHandle(statusBar.notification)
        if (replyHandle != null) {
            replyHandles[statusBar.key] = replyHandle
        }

        val message = IncomingMessage(
            key = statusBar.key,
            packageName = pkg,
            sender = sender.ifEmpty { "Unknown" },
            text = text,
            timestampMs = statusBar.postTime,
            hasInlineReply = replyHandle != null
        )
        recentMessages[statusBar.key] = message
        latestMessage = message
        onNewMessage?.invoke(message)
        Log.d(TAG, "Captured notification from $pkg (replyable=${replyHandle != null})")
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        replyHandles.remove(key)
        recentMessages.remove(key)
    }

    private fun isMessagingOrInteresting(pkg: String, notification: Notification): Boolean {
        if (notification.category == Notification.CATEGORY_MESSAGE) return true
        if (findReplyHandle(notification) != null) return true
        return pkg.contains("whatsapp") ||
            pkg.contains("messenger") ||
            pkg.contains("telegram") ||
            pkg.contains("sms") ||
            pkg.contains("messaging")
    }

    private fun findReplyHandle(notification: Notification): ReplyHandle? {
        val actions = notification.actions ?: return null
        for (action in actions) {
            val inputs = action.remoteInputs ?: continue
            for (input in inputs) {
                if (input.allowFreeFormInput) {
                    return ReplyHandle(action, input)
                }
            }
        }
        return null
    }

    fun sendInlineReply(notificationKey: String, replyText: String): Boolean {
        val handle = replyHandles[notificationKey] ?: return false
        val intent = Intent()
        val bundle = Bundle().apply {
            putCharSequence(handle.remoteInput.resultKey, replyText)
        }
        RemoteInput.addResultsToIntent(arrayOf(handle.remoteInput), intent, bundle)
        return try {
            handle.action.actionIntent.send(this, 0, intent)
            Log.d(TAG, "Inline reply dispatched for key=${notificationKey.take(16)}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Inline reply failed", e)
            false
        }
    }

    companion object {
        private const val TAG = "NotificationService"

        @Volatile
        var instance: NotificationService? = null

        @Volatile
        var latestMessage: IncomingMessage? = null

        private val recentMessages = ConcurrentHashMap<String, IncomingMessage>()
        private val replyHandles = ConcurrentHashMap<String, ReplyHandle>()

        var onNewMessage: ((IncomingMessage) -> Unit)? = null

        fun getRecentMessages(): List<IncomingMessage> =
            recentMessages.values.sortedByDescending { it.timestampMs }
    }
}
