package vn.scamshield

import android.app.Notification
import android.content.Context
import android.os.Build
import android.util.Log
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import java.util.LinkedHashMap

/** Đọc phần nội dung ứng dụng nhắn tin công bố trong thông báo; không truy cập kho chat riêng của ứng dụng. */
class SocialListener : NotificationListenerService() {
    companion object {
        private const val TAG = "ScamShieldChatScan"

        val apps = mapOf(
            "com.zing.zalo" to "Zalo",
            "com.facebook.orca" to "Messenger",
            "com.facebook.mlite" to "Messenger Lite",
            "com.facebook.katana" to "Facebook",
            "org.telegram.messenger" to "Telegram",
            "com.viber.voip" to "Viber",
            "com.instagram.android" to "Instagram",
            "com.whatsapp" to "WhatsApp",
            "com.zhiliaoapp.musically" to "TikTok",
            "com.ss.android.ugc.trill" to "TikTok",
            "com.google.android.apps.messaging" to "Tin nhắn Google",
            "com.samsung.android.messaging" to "Tin nhắn Samsung",
            "com.android.mms" to "Tin nhắn Android"
        )

        fun enabled(c: Context) =
            NotificationManagerCompat.getEnabledListenerPackages(c).contains(c.packageName)
    }

    private data class IncomingMessage(
        val sender: String,
        val body: String,
        val timestamp: Long
    )

    private fun isSelfSenderLabel(value: String): Boolean =
        value.trim().lowercase() in setOf("bạn", "you", "me", "tôi")

    private fun withoutChatUrls(value: String): String =
        Regex("""(?i)\b(?:https?://|www\.)\S+""").replace(value, " ").trim()

    // Một thông báo MessagingStyle có thể được đăng lại nhiều lần với cả lịch sử cũ.
    // Cache có giới hạn ngăn phân tích/cảnh báo trùng mà không giữ nội dung tin nhắn trong RAM lâu dài.
    private val recentlySeen = LinkedHashMap<String, Long>()
    // Chỉ giữ ngữ cảnh gần đây trong RAM để ghép các tin liên tiếp cùng một cuộc trò chuyện.
    private val recentConversationContext = LinkedHashMap<String, MutableList<IncomingMessage>>()

    @Synchronized
    private fun appendConversationContext(key: String, item: IncomingMessage) {
        if (item.sender == "Bạn" || item.body.isBlank()) return
        val now = System.currentTimeMillis()
        val messages = recentConversationContext.getOrPut(key) { mutableListOf() }
        messages.removeAll { now - it.timestamp > 5 * 60 * 1000L }
        if (messages.none { it.timestamp == item.timestamp && it.sender == item.sender && it.body == item.body }) {
            messages += item
        }
        messages.sortBy { it.timestamp }
        while (messages.size > 8) messages.removeAt(0)
        while (recentConversationContext.size > 80) {
            val iterator = recentConversationContext.entries.iterator()
            if (iterator.hasNext()) { iterator.next(); iterator.remove() } else break
        }
    }

    @Synchronized
    private fun conversationContext(key: String, fallback: String): String {
        val now = System.currentTimeMillis()
        val messages = recentConversationContext[key] ?: return fallback
        messages.removeAll { now - it.timestamp > 5 * 60 * 1000L }
        return messages.joinToString("\n") { "${it.sender}: ${it.body}" }
            .takeLast(3500)
            .ifBlank { fallback }
    }

    @Synchronized
    private fun markIfNew(key: String): Boolean {
        val now = System.currentTimeMillis()
        val iterator = recentlySeen.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value > 10 * 60 * 1000L) iterator.remove()
        }
        if (recentlySeen.containsKey(key)) return false
        recentlySeen[key] = now
        while (recentlySeen.size > 512) {
            val oldest = recentlySeen.entries.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            } else break
        }
        return true
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        VoipCallMonitor.onNotificationRemoved(this, sbn.packageName, sbn.key)
        super.onNotificationRemoved(sbn)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val notification = sbn.notification
        val callText = listOf(
            notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
            notification.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty(),
            notification.extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        ).filter { it.isNotBlank() }.joinToString(" ")
        val callActions = notification.actions?.mapNotNull { it.title?.toString() }.orEmpty()
        VoipCallMonitor.observeNotification(
            this,
            sbn.packageName,
            sbn.key,
            notification.category,
            notification.flags and Notification.FLAG_ONGOING_EVENT != 0,
            callText,
            callActions
        )

        val extras = notification.extras ?: return

        if (sbn.packageName in Habit.bankApps) {
            val text = (extras.getCharSequence(Notification.EXTRA_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: "").toString()
            if (text.isNotBlank()) Habit.onText(this, text)
            return
        }

        val app = apps[sbn.packageName] ?: return
        // Bỏ thông báo tổng hợp của nhóm; từng thông báo con mới chứa tin nhắn cụ thể.
        if (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val conversationTitle =
            extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString().orEmpty()
        // shortcutId belongs to Notification (API 26+), not StatusBarNotification.
        val shortcutId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            sbn.notification.shortcutId.orEmpty()
        } else ""
        val conversationIdentity = shortcutId.ifBlank {
            conversationTitle.ifBlank { title }
        }
        if (conversationIdentity.isBlank()) return
        // New thread key prevents earlier notifications, which could contain self-sent
        // messages mislabelled as OTHER, from being mixed into the corrected transcript.
        val conversationKey = sbn.packageName + "|incoming-v2|" + conversationIdentity.trim().lowercase()

        val captured = mutableListOf<IncomingMessage>()
        var newestIncoming: IncomingMessage? = null
        var hasStructuredMessages = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val current = Notification.MessagingStyle.Message.getMessagesFromBundleArray(
                extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            )
            val historic = Notification.MessagingStyle.Message.getMessagesFromBundleArray(
                extras.getParcelableArray(Notification.EXTRA_HISTORIC_MESSAGES)
            )
            hasStructuredMessages = current.isNotEmpty() || historic.isNotEmpty()

            fun captureStructuredIncoming(
                item: Notification.MessagingStyle.Message,
                isCurrent: Boolean
            ) {
                val body = item.text?.toString()?.trim().orEmpty()
                if (body.isBlank()) return

                // Android MessagingStyle specifies senderPerson=null for a message
                // sent by the device owner. Never replace null with the chat title.
                val person = item.senderPerson
                if (person == null) {
                    Log.d(TAG, "Skipped MessagingStyle message from current user")
                    return
                }
                val senderName = person.name?.toString()?.trim().orEmpty()
                if (senderName.isBlank() || isSelfSenderLabel(senderName)) {
                    Log.d(TAG, "Skipped MessagingStyle message without a verified remote sender")
                    return
                }

                val entry = IncomingMessage(senderName, body, item.timestamp)
                captured += entry
                if (isCurrent &&
                    (newestIncoming == null || entry.timestamp > newestIncoming!!.timestamp)
                ) {
                    newestIncoming = entry
                }
            }

            historic.forEach { captureStructuredIncoming(it, false) }
            current.forEach { captureStructuredIncoming(it, true) }
        }

        // Non-MessagingStyle notifications do not reliably identify whether a line
        // was sent by the device owner or received from another person. Skip them rather
        // than guessing from the title, which can be the chat/contact name in both cases.
        if (newestIncoming == null && !hasStructuredMessages) {
            val hasText = (
                extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                    ?: extras.getCharSequence(Notification.EXTRA_TEXT)
                    ?: extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                        ?.joinToString(" ")
                    ?: ""
                ).toString().isNotBlank()
            if (hasText) {
                Log.d(TAG, "Skipped non-MessagingStyle notification: sender direction unavailable")
            }
        }

        val uniqueMessages = captured.distinctBy {
            it.timestamp.toString() + "|" + it.sender + "|" + it.body
        }
        // Lưu lịch sử đúng đối tượng đã chọn; cảnh báo cục bộ vẫn hoạt động với mọi ứng dụng được hỗ trợ.
        var newestIncomingIsNew = false
        var newestMonitoredTargetId: String? = null
        uniqueMessages.forEach { item ->
            val eventKey = conversationKey + "|" + item.timestamp + "|" +
                item.sender + "|" + item.body.hashCode()
            val newInMemoryWindow = markIfNew(eventKey)
            if (!newInMemoryWindow) return@forEach
            appendConversationContext(conversationKey, item)

            val threadTitle = conversationTitle.ifBlank { title }
            val matchedTargetId = MonitorStore.findSocialTarget(
                this, item.sender, sbn.packageName, threadTitle
            )
            val capturedTargetId = MonitorStore.captureSocial(
                this,
                item.sender,
                item.body,
                sbn.packageName,
                item.timestamp,
                threadTitle,
                conversationKey
            )
            // Chỉ lập lịch AI cho tin mới thực sự được lưu và đúng thread đã theo dõi.
            if (capturedTargetId != null && item.sender != "Bạn") {
                ConversationAiMonitor.schedule(this, capturedTargetId, conversationKey)
            }
            // Even if the database already contains this notification, retain its tracked
            // target ID so old notifications cannot trigger a second scam warning.
            val targetId = capturedTargetId ?: matchedTargetId
            if (item == newestIncoming && item.sender != "Bạn") {
                if (matchedTargetId != null) {
                    // For watched contacts, only a successful database insert means a
                    // genuinely new message. Replayed notification history conflicts on ID.
                    newestIncomingIsNew = capturedTargetId != null
                } else {
                    // Preserve immediate local detection for contacts not in the watch list.
                    newestIncomingIsNew = newInMemoryWindow
                }
            }
            if (targetId != null && item == newestIncoming) {
                newestMonitoredTargetId = targetId
            }
        }

        if (AiOnlyExperiment.isEnabled(this)) {
            val latestIncoming = newestIncoming
            if (newestIncomingIsNew && latestIncoming != null &&
                latestIncoming.sender != "Bạn" && newestMonitoredTargetId == null
            ) {
                val latestText = withoutChatUrls(conversationContext(conversationKey, latestIncoming.body))
                if (latestText.isNotBlank()) {
                    AiOnlyMessageWorker.enqueue(
                        this,
                        "social",
                        conversationKey,
                        latestIncoming.sender,
                        latestText
                    )
                }
            }
            // Tracked conversations were already queued through ConversationAiMonitor above.
            // The local keyword/rule warning path is intentionally bypassed in this experiment.
            return
        }

        // Ghép tối đa 8 tin mới nhất trong 5 phút của đúng cuộc trò chuyện để không bỏ sót dấu hiệu chia nhỏ.
        val newest = newestIncoming
        if (newestIncomingIsNew && newest != null && newest.sender != "Bạn") {
            val contextText = withoutChatUrls(conversationContext(conversationKey, newest.body))
            if (contextText.isBlank()) {
                Log.d(TAG, "Skip local chat warning: incoming notification contains only URL(s)")
                return
            }
            val risk = ScamDetector.analyzeConversation(contextText)
            if (risk.level >= 1) {
                // Old notification history is rejected by the persistent message insert above.
                // A genuinely new message remains alertable even if the contact was flagged before.
                newestMonitoredTargetId?.let {
                    MonitorStore.markTargetRisk(this, it, risk.level, risk.reasons, "social_notification")
                }
                val warning = ScamWarningCopy.fromReasons(risk.reasons)
                val alertTitle = warning.title + " trên " + app
                val alertDetails = "Từ " + newest.sender + ": " + warning.message
                Store.log(
                    this,
                    if (risk.level == 2) 2 else 1,
                    alertTitle + " từ " + newest.sender,
                    alertDetails
                )
                Notifier.show(
                    this,
                    alertTitle,
                    alertDetails,
                    chatAlert = true,
                    chatSenderName = newest.sender,
                    chatRiskLevel = risk.level,
                    chatAnnouncement = warning.message
                )
                Alerter.fire(this, risk.level)
            }
            FloatingSafetyStatus.updateLocal(
                this,
                risk.score,
                risk.reasons.joinToString(" · ").ifBlank {
                    "Chưa thấy dấu hiệu rủi ro nổi bật trong thông báo chat vừa nhận."
                },
                "$app · phân tích tại máy"
            )
        }
    }
}
