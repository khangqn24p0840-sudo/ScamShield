package vn.scamshield

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import java.util.LinkedHashMap

/** Đọc phần nội dung ứng dụng nhắn tin công bố trong thông báo; không truy cập kho chat riêng của ứng dụng. */
class SocialListener : NotificationListenerService() {
    companion object {
        private const val SOCIAL_CALL_CHANNEL_ID = "social_call_detection"
        private val socialCallPackages = setOf(
            "com.facebook.orca",
            "com.facebook.mlite",
            "com.facebook.katana",
            "com.zing.zalo",
            "org.telegram.messenger",
            "com.viber.voip",
            "com.whatsapp",
            "com.instagram.android"
        )
        private val recentSocialCallPrompts = LinkedHashMap<String, Long>()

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
        val timestamp: Long,
        val senderIdentity: String = ""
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
    private fun recentMessagesFromSender(
        key: String,
        senderIdentity: String,
        senderName: String
    ): List<IncomingMessage> {
        val now = System.currentTimeMillis()
        val messages = recentConversationContext[key] ?: return emptyList()
        messages.removeAll { now - it.timestamp > 5 * 60 * 1000L }
        // Prefer the stable platform sender key; use a display name only as a fallback.
        val scopedMessages = when {
            senderIdentity.isNotBlank() ->
                messages.filter { it.senderIdentity == senderIdentity }
            senderName.isNotBlank() && senderName != "Người gửi" ->
                messages.filter { it.sender.equals(senderName, ignoreCase = true) }
            else -> emptyList()
        }
        return scopedMessages.toList()
    }

    private fun conversationContext(
        key: String,
        fallback: String,
        senderIdentity: String,
        senderName: String
    ): String =
        recentMessagesFromSender(key, senderIdentity, senderName)
            .joinToString("\n") { "${it.sender}: ${it.body}" }
            .takeLast(3500)
            .ifBlank { fallback }

    @Suppress("DEPRECATION")
    private fun legacyMessagingSenderName(
        message: Notification.MessagingStyle.Message
    ): String? = message.sender?.toString()?.trim()?.takeIf { it.isNotBlank() }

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

    private fun fallbackSenderName(
        title: String,
        conversationTitle: String,
        isGroupConversation: Boolean
    ): String? = SocialSenderResolver.fallbackName(title, conversationTitle, isGroupConversation)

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

    @Synchronized
    private fun shouldPromptForSocialCall(key: String): Boolean {
        val now = System.currentTimeMillis()
        val iterator = recentSocialCallPrompts.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value > 10 * 60 * 1000L) iterator.remove()
        }
        if (recentSocialCallPrompts.containsKey(key)) return false
        recentSocialCallPrompts[key] = now
        while (recentSocialCallPrompts.size > 128) {
            val oldest = recentSocialCallPrompts.entries.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            } else break
        }
        return true
    }

    private fun isIncomingSocialCall(
        sbn: StatusBarNotification,
        extras: android.os.Bundle
    ): Boolean {
        if (sbn.packageName !in socialCallPackages) return false
        val notification = sbn.notification
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return false

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = listOf(
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty(),
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty(),
            extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        ).joinToString(" ")
        val actionTitles = notification.actions.orEmpty().mapNotNull { it.title?.toString() }
        val normalized = ScamDetector.norm("$title $body ${actionTitles.joinToString(" ")}")
        val incomingWords = Regex(
            """\b(incoming call|incoming video call|incoming voice call|is calling you|calling you|cuoc goi den|goi den|goi video den|goi thoai den|dang goi cho ban)\b"""
        ).containsMatchIn(normalized)
        val hasAnswerAction = actionTitles.any {
            Regex("""\b(answer|accept|tra loi|chap nhan|nhan cuoc goi)\b""")
                .containsMatchIn(ScamDetector.norm(it))
        }
        val hasDeclineAction = actionTitles.any {
            Regex("""\b(decline|reject|refuse|tu choi)\b""")
                .containsMatchIn(ScamDetector.norm(it))
        }
        val callCategory = notification.category == Notification.CATEGORY_CALL

        // Require evidence of an incoming call, not an ongoing-call notification.
        return (callCategory && (incomingWords || (hasAnswerAction && hasDeclineAction))) ||
            (!callCategory && incomingWords && hasAnswerAction && hasDeclineAction)
    }

    private fun postSocialCallPrompt(
        sbn: StatusBarNotification,
        appName: String,
        extras: android.os.Bundle
    ) {
        if (!shouldPromptForSocialCall(sbn.key)) return
        try {
            val manager = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        SOCIAL_CALL_CHANNEL_ID,
                        "Phát hiện cuộc gọi mạng xã hội",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "Thông báo khi Messenger, Zalo hoặc ứng dụng chat có cuộc gọi đến."
                    }
                )
            }

            val caller = extras.getCharSequence(Notification.EXTRA_TITLE)
                ?.toString()?.trim()?.takeIf { it.isNotBlank() }
            val callKey = sbn.key
            val promptIntent = Intent(this, SocialCallPromptActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(SocialCallPromptActivity.EXTRA_APP_NAME, appName)
                putExtra(SocialCallPromptActivity.EXTRA_CALLER_NAME, caller.orEmpty())
                putExtra(SocialCallPromptActivity.EXTRA_CALL_KEY, callKey)
            }
            val requestCode = 0x5300 + (callKey.hashCode() and 0x0FFF)
            val pendingIntent = PendingIntent.getActivity(
                this,
                requestCode,
                promptIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val text = if (caller.isNullOrBlank()) {
                "Có cuộc gọi đến trên $appName. Chạm để chọn có phân tích lời thoại hay không."
            } else {
                "Có cuộc gọi từ $caller trên $appName. Chạm để chọn có phân tích lời thoại hay không."
            }
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, SOCIAL_CALL_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this).setPriority(Notification.PRIORITY_HIGH)
            }
            builder
                .setSmallIcon(android.R.drawable.sym_call_incoming)
                .setContentTitle("Phát hiện cuộc gọi $appName")
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(
                    "$text ScamShield chỉ bật micro sau khi bạn xác nhận."
                ))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_CALL)
                .addAction(android.R.drawable.ic_btn_speak_now, "Phân tích", pendingIntent)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setTimeoutAfter(120_000L)
            }
            manager.notify(requestCode, builder.build())
            Log.i(
                "ScamShieldSocialCall",
                "Incoming call prompt posted: app=$appName, notificationKeyHash=${callKey.hashCode()}"
            )
        } catch (error: Exception) {
            Log.e("ScamShieldSocialCall", "Could not post incoming social-call prompt", error)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val extras = sbn.notification.extras ?: return
        if (sbn.packageName == packageName) return

        val socialAppName = apps[sbn.packageName]
        if (socialAppName != null && isIncomingSocialCall(sbn, extras)) {
            postSocialCallPrompt(sbn, socialAppName, extras)
            return
        }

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
        var hasMessagingStylePayload = false
        var allowNotificationBodyFallback = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val current = Notification.MessagingStyle.Message.getMessagesFromBundleArray(
                extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            )
            val historic = Notification.MessagingStyle.Message.getMessagesFromBundleArray(
                extras.getParcelableArray(Notification.EXTRA_HISTORIC_MESSAGES)
            )
            hasMessagingStylePayload = current.isNotEmpty() || historic.isNotEmpty()
            // If the app supplied current messages but all are from the device user,
            // do not reinterpret EXTRA_TEXT as a message from the contact.
            allowNotificationBodyFallback = current.isEmpty()
            val isGroupConversation = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)
            val fallbackName = fallbackSenderName(title, conversationTitle, isGroupConversation)

            fun appendMessagingMessage(item: Notification.MessagingStyle.Message, currentMessage: Boolean) {
                val body = item.text?.toString()?.trim().orEmpty()
                if (body.isBlank()) return
                val person = item.senderPerson
                val resolved = SocialSenderResolver.resolveMessagingStyleSender(
                    hasSenderPerson = person != null,
                    personName = person?.name?.toString(),
                    personKey = person?.key,
                    personUri = person?.uri?.toString(),
                    legacySenderName = legacyMessagingSenderName(item),
                    fallbackName = fallbackName
                )
                val entry = IncomingMessage(
                    resolved.displayName,
                    body,
                    item.timestamp,
                    resolved.identity
                )
                captured += entry
                if (currentMessage && !resolved.isOutgoing &&
                    (newestIncoming == null || entry.timestamp > newestIncoming!!.timestamp)
                ) {
                    newestIncoming = entry
                }
                if (currentMessage) {
                    Log.d(
                        "ScamShieldNotificationScan",
                        "MessagingStyle sender parsed: package=${sbn.packageName}, " +
                            "source=${resolved.identitySource}, outgoing=${resolved.isOutgoing}, " +
                            "group=$isGroupConversation"
                    )
                }
            }

            historic.forEach { appendMessagingMessage(it, false) }
            current.forEach { appendMessagingMessage(it, true) }
        }

        // When only historic MessagingStyle messages exist, allow the explicit notification
        // body as a last resort only if it is not a replay of already captured content.
        if (newestIncoming == null &&
            (!hasMessagingStylePayload || (allowNotificationBodyFallback &&
                captured.none { it.body.equals(
                    (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                        ?: extras.getCharSequence(Notification.EXTRA_TEXT)
                        ?: "").toString().trim(),
                    ignoreCase = true
                ) }))
        ) {
            val body = (
                extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                    ?: extras.getCharSequence(Notification.EXTRA_TEXT)
                    ?: extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                        ?.joinToString(" ")
                    ?: ""
                ).toString().trim()
            if (body.isNotBlank()) {
                val isGroupConversation = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)
                val fallbackName = fallbackSenderName(title, conversationTitle, isGroupConversation)
                val fallback = IncomingMessage(
                    fallbackName ?: "Người gửi",
                    body,
                    sbn.postTime,
                    fallbackName?.let { "name:$it" }.orEmpty()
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
        if (newestIncomingIsNew && newest != null && !newest.sender.equals("Bạn", ignoreCase = true)) {
            // Avoid mixing different group members into one sender's reputation/context.
            val contextText = conversationContext(conversationKey, newest.body, newest.senderIdentity, newest.sender)
            val risk = ScamDetector.analyzeConversation(contextText)
            if (risk.level >= 1) {
                newestMonitoredTargetId?.let {
                    MonitorStore.markTargetRisk(this, it, risk.level, risk.reasons, "social_notification")
                }

                val individualRisk = ScamDetector.analyzeConversation(newest.body)
                val isDebtTransferSequence = risk.reasons.any {
                    it.startsWith("Chuỗi đòi nợ kèm nhiều lần chuyển tiền")
                }
                val senderEvidenceMessages = if (
                    isDebtTransferSequence && newest.senderIdentity.isNotBlank()
                ) {
                    recentMessagesFromSender(
                        conversationKey,
                        newest.senderIdentity,
                        newest.sender
                    ).filter { SocialSenderResolver.isDebtTransferEvidenceMessage(it.body) }
                } else {
                    emptyList()
                }

                // Count the individual warning, or the component messages that together
                // completed the contextual debt-transfer pattern. Benign follow-ups are excluded.
                val senderEvents = LinkedHashMap<String, IncomingMessage>()
                if (individualRisk.level >= 1) {
                    senderEvents["${newest.timestamp}|${newest.body}"] = newest
                }
                senderEvidenceMessages.forEach { item ->
                    senderEvents["${item.timestamp}|${item.body}"] = item
                }

                val senderProfile = if (newest.senderIdentity.isNotBlank()) {
                    var savedProfile: SenderReputation? = null
                    senderEvents.values.forEach { item ->
                        savedProfile = SenderTrustStore.recordSuspicious(
                            context = this,
                            packageName = sbn.packageName,
                            conversationKey = conversationKey,
                            senderIdentity = newest.senderIdentity,
                            displayName = newest.sender,
                            eventFingerprint = "${item.timestamp}|${item.body}"
                        ) ?: savedProfile
                    }
                    savedProfile ?: SenderTrustStore.findProfile(
                        context = this,
                        packageName = sbn.packageName,
                        conversationKey = conversationKey,
                        senderIdentity = newest.senderIdentity,
                        displayName = newest.sender
                    )
                } else null

                Log.d(
                    "ScamShieldNotificationScan",
                    "Sender reputation: identityAvailable=${newest.senderIdentity.isNotBlank()}, " +
                        "individualRisk=${individualRisk.level}, contextualEvents=${senderEvidenceMessages.size}, " +
                        "count=${senderProfile?.suspiciousCount ?: 0}, shouldAsk=${senderProfile?.shouldAsk ?: false}"
                )

                if (senderProfile != null &&
                    SenderTrustStore.shouldSuppressTrustedWarning(risk, senderProfile.decision)
                ) {
                    Log.i(
                        "ScamShieldNotificationScan",
                        "Trusted sender low-level warning suppressed: sender=${newest.sender} count=${senderProfile.suspiciousCount}"
                    )
                    return
                }

                val trustPrompt = senderProfile?.shouldAsk == true
                val warning = ScamWarningCopy.fromReasons(risk.reasons)
                val promptText =
                    "Tin nhắn này đến từ ${newest.sender}, họ đã có dấu hiệu lừa đảo. Bạn có muốn tiếp tục trò chuyện không."
                val alertTitle = when {
                    trustPrompt -> "Cảnh báo người gửi"
                    senderProfile?.decision == SenderTrustStore.UNTRUSTED ->
                        "Cảnh báo: Người gửi đã bị đánh dấu không tin tưởng"
                    senderProfile?.decision == SenderTrustStore.TRUSTED ->
                        "Cảnh báo mạnh từ người gửi đã được tin tưởng"
                    else -> warning.title + " trên " + app
                }
                val alertDetails = when {
                    trustPrompt ->
                        "$promptText Đã ghi nhận ${senderProfile?.suspiciousCount ?: 2} tin nhắn có dấu hiệu đáng ngờ từ người này."
                    senderProfile?.decision == SenderTrustStore.UNTRUSTED ->
                        "Bạn đã chọn Không tin tưởng ${newest.sender}. Tin nhắn mới tiếp tục có dấu hiệu đáng ngờ. " + warning.message
                    senderProfile?.decision == SenderTrustStore.TRUSTED ->
                        "Dù bạn đã chọn Tin tưởng ${newest.sender}, tin nhắn mới có bằng chứng rủi ro mạnh. " + warning.message
                    else -> "Từ ${newest.sender}: " + warning.message
                }

                val normalAlertKey = Notifier.chatMessageDedupeKey(
                    sbn.packageName,
                    conversationTitle.ifBlank { title },
                    newest.body
                )
                val alertKey = if (trustPrompt) {
                    "sender-trust-prompt|${senderProfile?.key}|${senderProfile?.suspiciousCount}"
                } else normalAlertKey

                val shown = Notifier.show(
                    this,
                    alertTitle,
                    alertDetails,
                    chatAlert = true,
                    chatSenderName = newest.sender,
                    chatRiskLevel = risk.level,
                    chatAnnouncement = if (trustPrompt) promptText else warning.message,
                    feedbackEventId = if (trustPrompt) null else AppChatMonitor.newEventId(),
                    feedbackCategory = risk.reasons.take(3).joinToString("|").ifBlank { "SOCIAL_NOTIFICATION" },
                    feedbackConfidence = if (risk.level >= 2) "HIGH" else "MEDIUM",
                    learningText = if (trustPrompt) null else contextText,
                    dedupeKey = alertKey,
                    alertLevel = risk.level,
                    senderTrustPrompt = trustPrompt,
                    senderMemoryKey = senderProfile?.key,
                    senderDisplayName = senderProfile?.displayName ?: newest.sender,
                    senderSuspiciousCount = senderProfile?.suspiciousCount ?: 0
                )
                if (shown) {
                    Store.log(
                        this,
                        if (risk.level == 2) 2 else 1,
                        alertTitle + " từ " + newest.sender,
                        alertDetails.take(700)
                    )
                    Alerter.fire(this, risk.level)
                }
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        super.onNotificationRemoved(sbn)
        if (sbn.packageName in socialCallPackages) {
            synchronized(this) {
                recentSocialCallPrompts.remove(sbn.key)
            }
        }
    }
}
