package vn.scamshield
import android.Manifest
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import java.security.MessageDigest
import java.text.Normalizer
import java.util.LinkedHashMap
import java.util.Locale

object Notifier {
    private const val DEDUPE_WINDOW_MS = 90_000L
    // Cross-source chat dedupe only needs to cover near-simultaneous notification/accessibility scans.
    private const val CHAT_MESSAGE_DEDUPE_WINDOW_MS = 15_000L

    /**
     * Shared key for the same visible incoming message detected by notification and
     * Accessibility. Dedupe one message, never the entire conversation.
     */
    fun chatMessageDedupeKey(packageName: String, conversationTitle: String, messageText: String): String {
        fun normalizePart(value: String): String {
            val decomposed = Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            return decomposed.replace(Regex("\\p{Mn}+"), "")
                .replace('đ', 'd')
                .replace(Regex("[^a-z0-9 ]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        val identity = listOf(
            packageName.trim().lowercase(Locale.ROOT),
            normalizePart(conversationTitle),
            normalizePart(messageText)
        ).joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
            .take(16)
            .joinToString("") { "%02x".format(it) }
        return "chat-message|$digest"
    }

    private data class RecentAlert(
        val atElapsedMs: Long,
        val level: Int,
        val notificationId: Int
    )

    // Same alert key updates one notification and suppresses repeat speech/vibration.
    private val recentAlerts = LinkedHashMap<String, RecentAlert>()

    private fun claimAlert(key: String, level: Int): Int? = synchronized(recentAlerts) {
        val now = SystemClock.elapsedRealtime()
        val dedupeWindowMs = if (key.startsWith("chat-message|")) {
            CHAT_MESSAGE_DEDUPE_WINDOW_MS
        } else {
            DEDUPE_WINDOW_MS
        }
        val iterator = recentAlerts.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value.atElapsedMs > DEDUPE_WINDOW_MS) iterator.remove()
        }

        val previous = recentAlerts[key]
        if (previous != null &&
            now - previous.atElapsedMs <= dedupeWindowMs &&
            level <= previous.level
        ) {
            return@synchronized null
        }

        val id = previous?.notificationId
            ?: (0x40000000 or (key.hashCode() and 0x3fffffff))
        recentAlerts[key] = RecentAlert(now, maxOf(level, previous?.level ?: 0), id)
        while (recentAlerts.size > 512) {
            val oldest = recentAlerts.entries.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            } else break
        }
        id
    }

    @Suppress("DEPRECATION")
    fun show(
        c: Context,
        title: String,
        text: String,
        blockNum: String? = null,
        speechText: String? = null,
        feedbackEventId: String? = null,
        feedbackCategory: String = "CHAT_RISK",
        feedbackConfidence: String = "UNKNOWN",
        chatAlert: Boolean = false,
        chatSenderName: String? = null,
        chatRiskLevel: Int = 1,
        chatAnnouncement: String? = null,
        learningText: String? = null,
        dedupeKey: String? = null,
        alertLevel: Int = 1,
        senderTrustPrompt: Boolean = false,
        senderMemoryKey: String? = null,
        senderDisplayName: String? = null,
        senderSuspiciousCount: Int = 0
    ): Boolean {
        val key = dedupeKey?.takeIf { it.isNotBlank() }
            ?: (title.trim() + "|" + text.trim())
        val nid = claimAlert(key, alertLevel.coerceIn(0, 2)) ?: return false

        // Speech is independent of POST_NOTIFICATIONS: an alert can still be spoken
        // when Android notification permission has not been granted.
        if (chatAlert) VoiceAlerter.speakChatAlert(c, chatSenderName, chatRiskLevel, chatAnnouncement)
        else VoiceAlerter.speakAlert(c, title, speechText)
        if (Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return true
        // Feedback buttons are useful only when a matching local-learning candidate exists.
        val canOfferSenderDecision = senderTrustPrompt && !senderMemoryKey.isNullOrBlank()
        val canOfferFeedback = !canOfferSenderDecision &&
            !feedbackEventId.isNullOrBlank() && !learningText.isNullOrBlank()
        if (canOfferFeedback) {
            LocalFeedbackLearner.recordCandidate(c, feedbackEventId!!, learningText!!, feedbackCategory)
        }
        val nm = c.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("scam", "Cảnh báo lừa đảo", NotificationManager.IMPORTANCE_HIGH))
        val contentIntent = if (canOfferSenderDecision) {
            Intent(c, SenderTrustPromptActivity::class.java)
                .putExtra("sender_memory_key", senderMemoryKey)
                .putExtra("sender_display_name", senderDisplayName ?: "người gửi")
                .putExtra("sender_suspicious_count", senderSuspiciousCount)
        } else {
            Intent(c, MainActivity::class.java)
        }
        val pi = PendingIntent.getActivity(
            c,
            nid,
            contentIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, "scam") else Notification.Builder(c).setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL)
        b.setSmallIcon(android.R.drawable.ic_dialog_alert).setContentTitle(title).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(pi).setAutoCancel(true)
        if (canOfferSenderDecision) {
            b.setSubText("Đã ghi nhận $senderSuspiciousCount tin đáng ngờ · Chạm để chọn Tin tưởng hoặc Không tin tưởng")
        } else if (canOfferFeedback) {
            b.setSubText("Mở rộng thông báo để chọn Đúng hoặc Không đúng")
        }
        if (blockNum != null && !canOfferSenderDecision) {
            val ai = Intent(c, ActionReceiver::class.java).putExtra("num", blockNum).putExtra("nid", nid)
            b.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Chặn số này", PendingIntent.getBroadcast(c, nid, ai, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        if (canOfferSenderDecision) {
            val trusted = Intent(c, ActionReceiver::class.java)
                .putExtra("sender_memory_key", senderMemoryKey)
                .putExtra("sender_choice", SenderTrustStore.TRUSTED)
                .putExtra("sender_display_name", senderDisplayName ?: "người gửi")
                .putExtra("nid", nid)
            val untrusted = Intent(c, ActionReceiver::class.java)
                .putExtra("sender_memory_key", senderMemoryKey)
                .putExtra("sender_choice", SenderTrustStore.UNTRUSTED)
                .putExtra("sender_display_name", senderDisplayName ?: "người gửi")
                .putExtra("nid", nid)
            b.addAction(
                android.R.drawable.checkbox_on_background,
                "Tin tưởng",
                PendingIntent.getBroadcast(c, nid + 31, trusted, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            )
            b.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Không tin tưởng",
                PendingIntent.getBroadcast(c, nid + 32, untrusted, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            )
        } else if (canOfferFeedback) {
            val correct = Intent(c, ActionReceiver::class.java)
                .putExtra("feedback_event_id", feedbackEventId)
                .putExtra("feedback_correct", true)
                .putExtra("feedback_category", feedbackCategory)
                .putExtra("feedback_confidence", feedbackConfidence)
                .putExtra("nid", nid)
            val incorrect = Intent(c, ActionReceiver::class.java)
                .putExtra("feedback_event_id", feedbackEventId)
                .putExtra("feedback_correct", false)
                .putExtra("feedback_category", feedbackCategory)
                .putExtra("feedback_confidence", feedbackConfidence)
                .putExtra("nid", nid)
            b.addAction(android.R.drawable.checkbox_on_background, "Đúng", PendingIntent.getBroadcast(c, nid + 1, correct, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            b.addAction(android.R.drawable.ic_menu_help, "Không đúng", PendingIntent.getBroadcast(c, nid + 2, incorrect, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        nm.notify(nid, b.build())
        return true
    }
}

class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val senderMemoryKey = i.getStringExtra("sender_memory_key")
        val senderChoice = i.getStringExtra("sender_choice")
        if (!senderMemoryKey.isNullOrBlank() &&
            (senderChoice == SenderTrustStore.TRUSTED || senderChoice == SenderTrustStore.UNTRUSTED)
        ) {
            val saved = SenderTrustStore.setDecision(
                c,
                senderMemoryKey,
                senderChoice == SenderTrustStore.TRUSTED
            )
            c.getSystemService(NotificationManager::class.java).cancel(i.getIntExtra("nid", 0))
            val displayName = i.getStringExtra("sender_display_name") ?: "Người gửi"
            val message = when {
                !saved -> "Chưa lưu được lựa chọn cho $displayName."
                senderChoice == SenderTrustStore.TRUSTED ->
                    "Đã ghi nhớ $displayName là người bạn chọn Tin tưởng. ScamShield vẫn cảnh báo nếu xuất hiện bằng chứng lừa đảo mạnh."
                else ->
                    "Đã ghi nhớ $displayName là người bạn chọn Không tin tưởng. ScamShield sẽ tiếp tục cảnh báo khi họ gửi nội dung đáng ngờ."
            }
            Toast.makeText(c, message, Toast.LENGTH_LONG).show()
            return
        }

        val feedbackId = i.getStringExtra("feedback_event_id")
        if (!feedbackId.isNullOrBlank()) {
            AppChatMonitor.recordFeedback(
                c,
                feedbackId,
                i.getStringExtra("feedback_category") ?: "CHAT_RISK",
                i.getStringExtra("feedback_confidence") ?: "UNKNOWN",
                i.getBooleanExtra("feedback_correct", false)
            )
            val isScam = i.getBooleanExtra("feedback_correct", false)
            val learningMessage = LocalFeedbackLearner.applyFeedback(c, feedbackId, isScam)
            c.getSystemService(NotificationManager::class.java).cancel(i.getIntExtra("nid", 0))
            Toast.makeText(c, learningMessage, Toast.LENGTH_LONG).show()
            return
        }
        val n = i.getStringExtra("num") ?: return
        Store.addBlock(c, n)
        c.getSystemService(NotificationManager::class.java).cancel(i.getIntExtra("nid", 0))
        Toast.makeText(c, "Đã chặn $n", Toast.LENGTH_SHORT).show()
    }
}
