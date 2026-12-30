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
            "com.google.android.apps.messaging" to "Tin nhắn Google"
        )

        fun enabled(c: Context) =
            NotificationManagerCompat.getEnabledListenerPackages(c).contains(c.packageName)
    }

    private data class IncomingMessage(
        val sender: String,
        val body: String,
        val timestamp: Long
    )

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

    private fun isMessageNotification(
        sbn: StatusBarNotification,
        extras: android.os.Bundle
    ): Boolean {
        if (sbn.notification.category == Notification.CATEGORY_MESSAGE) return true
        if (extras.containsKey(Notification.EXTRA_MESSAGES) ||
            extras.containsKey(Notification.EXTRA_HISTORIC_MESSAGES)
        ) return true
        return !extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?.toString()
            .isNullOrBlank()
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

    /**
     * Quét văn bản thông báo ngoài các ứng dụng chat đã có bộ phân tích riêng.
     * Chỉ dùng bộ quy tắc trên máy; không lưu transcript và không gửi nội dung lên server.
     */
    private fun scanGenericNotification(
        sbn: StatusBarNotification,
        extras: android.os.Bundle,
        preferredBody: String? = null
    ) {
        if (sbn.packageName == packageName) return
        if (!isMessageNotification(sbn, extras)) {
            Log.d("ScamShieldNotificationScan", "Skip non-message notification package=" + sbn.packageName)
            return
        }
        val messagingText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val current = Notification.MessagingStyle.Message.getMessagesFromBundleArray(
                extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            )
            val historical = Notification.MessagingStyle.Message.getMessagesFromBundleArray(
                extras.getParcelableArray(Notification.EXTRA_HISTORIC_MESSAGES)
            )
            (historical + current).joinToString("\n") { message ->
                val sender = message.senderPerson?.name?.toString().orEmpty()
                (if (sender.isBlank()) "" else "$sender: ") + message.text?.toString().orEmpty()
            }
        } else ""
        val parts = listOf(
            extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
            preferredBody.orEmpty(),
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty(),
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty(),
            extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty(),
            extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                ?.mapNotNull { it?.toString() }
                ?.joinToString("\n").orEmpty(),
            messagingText
        )
        val text = parts.map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString("\n")
            .take(5000)
        if (text.isBlank()) return

        val eventKey = "generic_notification|" + sbn.key + "|" + sbn.postTime + "|" + text.hashCode()
        if (!markIfNew(eventKey)) return

        val risk = ScamDetector.analyzeConversation(text)
        if (risk.level < 1) return

        val appLabel = runCatching {
            val info = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(sbn.packageName)
        val warning = ScamWarningCopy.fromReasons(risk.reasons)
        val title = warning.title + " trong thông báo"
        val details = "Ứng dụng: " + appLabel + ". " + warning.message

        val shown = Notifier.show(
            this, title, details.take(700),
            feedbackEventId = AppChatMonitor.newEventId(),
            feedbackCategory = risk.reasons.take(3).joinToString("|").ifBlank { "NOTIFICATION_TEXT" },
            feedbackConfidence = if (risk.level >= 2) "HIGH" else "MEDIUM",
            learningText = text,
            dedupeKey = "generic-message|${sbn.packageName}|${text.hashCode()}",
            alertLevel = risk.level
        )
        if (shown) {
            Store.log(this, risk.level, title, details.take(700))
            Alerter.fire(this, risk.level)
        }
        Log.i("ScamShieldNotificationScan", "Rule alert package=" + sbn.packageName + " score=" + risk.score)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val extras = sbn.notification.extras ?: return
        if (sbn.packageName == packageName) return

        if (sbn.packageName in Habit.bankApps) {
            val text = (extras.getCharSequence(Notification.EXTRA_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: "").toString()
            // Bank transaction notifications are not chat messages. Keep only the
            // dedicated local spending-habit analysis; never run generic scam chat rules.
            if (text.isNotBlank()) Habit.onText(this, text)
            return
        }

        val app = apps[sbn.packageName]
        if (app == null) {
            if (isMessageNotification(sbn, extras)) scanGenericNotification(sbn, extras)
            return
        }

        // TikTok also posts Shop, promotion, order and product notifications. Only
        // accept explicit messaging-style notifications as chat input.
        val isTikTokPackage = sbn.packageName == "com.zhiliaoapp.musically" ||
            sbn.packageName == "com.ss.android.ugc.trill"
        if (isTikTokPackage && !isMessageNotification(sbn, extras)) {
            Log.d("ScamShieldNotificationScan", "Skip TikTok non-chat notification")
            return
        }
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
        if (conversationIdentity.isBlank()) {
            scanGenericNotification(sbn, extras)
            return
        }
        val conversationKey = sbn.packageName + "|" + conversationIdentity.trim().lowercase()

        val captured = mutableListOf<IncomingMessage>()
        var newestIncoming: IncomingMessage? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val current = Notification.MessagingStyle.Message.getMessagesFromBundleArray(
                extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            )
            val historic = Notification.MessagingStyle.Message.getMessagesFromBundleArray(
                extras.getParcelableArray(Notification.EXTRA_HISTORIC_MESSAGES)
            )
            historic.forEach { item ->
                val body = item.text?.toString()?.trim().orEmpty()
                if (body.isNotBlank()) {
                    captured += IncomingMessage(item.senderPerson?.name?.toString()?.takeIf { it.isNotBlank() } ?: title.ifBlank { conversationTitle }.ifBlank { "Người gửi" }, body, item.timestamp)
                }
            }
            current.forEach { item ->
                val body = item.text?.toString()?.trim().orEmpty()
                if (body.isNotBlank()) {
                    val entry = IncomingMessage(item.senderPerson?.name?.toString()?.takeIf { it.isNotBlank() } ?: title.ifBlank { conversationTitle }.ifBlank { "Người gửi" }, body, item.timestamp)
                    captured += entry
                    // Ưu tiên tin mới nhất từ phía đối thoại; không để tin do chính người dùng gửi
                    // làm mất cảnh báo cho tin đến trong cùng một payload MessagingStyle.
                    if (entry.sender != "Bạn" &&
                        (newestIncoming == null || entry.timestamp > newestIncoming!!.timestamp)
                    ) {
                        newestIncoming = entry
                    }
                }
            }
        }

        // Fallback cả khi ứng dụng chỉ cung cấp lịch sử MessagingStyle nhưng không có
        // tin hiện tại. Một số phiên bản Zalo/Messenger đặt tin mới ở EXTRA_TEXT/EXTRA_BIG_TEXT.
        if (newestIncoming == null) {
            val body = (
                extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                    ?: extras.getCharSequence(Notification.EXTRA_TEXT)
                    ?: extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                        ?.joinToString(" ")
                    ?: ""
                ).toString().trim()
            if (body.isNotBlank()) {
                val fallback = IncomingMessage(
                    title.ifBlank { conversationTitle }.ifBlank { "Người gửi" },
                    body,
                    sbn.postTime
                )
                if (captured.none { it.sender == fallback.sender && it.body == fallback.body }) {
                    captured += fallback
                }
                newestIncoming = fallback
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

        // Ghép tối đa 8 tin mới nhất trong 5 phút của đúng cuộc trò chuyện để không bỏ sót dấu hiệu chia nhỏ.
        val newest = newestIncoming
        if (newestIncomingIsNew && newest != null && newest.sender != "Bạn") {
            val contextText = conversationContext(conversationKey, newest.body)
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
                // Use the same per-message key as Accessibility so both sources collapse
                // duplicate detection of one bubble, while later messages in this chat alert.
                val alertKey = Notifier.chatMessageDedupeKey(
                    sbn.packageName,
                    conversationTitle.ifBlank { title },
                    newest.body
                )
                val shown = Notifier.show(
                    this,
                    alertTitle,
                    alertDetails,
                    chatAlert = true,
                    chatSenderName = newest.sender,
                    chatRiskLevel = risk.level,
                    chatAnnouncement = warning.message,
                    feedbackEventId = AppChatMonitor.newEventId(),
                    feedbackCategory = risk.reasons.take(3).joinToString("|").ifBlank { "SOCIAL_NOTIFICATION" },
                    feedbackConfidence = if (risk.level >= 2) "HIGH" else "MEDIUM",
                    learningText = contextText,
                    dedupeKey = alertKey,
                    alertLevel = risk.level
                )
                if (shown) {
                    Store.log(
                        this,
                        if (risk.level == 2) 2 else 1,
                        alertTitle + " từ " + newest.sender,
                        alertDetails
                    )
                    Alerter.fire(this, risk.level)
                }
            }
        }
    }
}
