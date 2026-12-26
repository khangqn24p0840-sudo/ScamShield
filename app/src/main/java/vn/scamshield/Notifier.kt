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
import java.util.LinkedHashMap

object Notifier {
    private const val DEDUPE_WINDOW_MS = 90_000L

    private data class RecentAlert(
        val atElapsedMs: Long,
        val level: Int,
        val notificationId: Int
    )

    // Same alert key updates one notification and suppresses repeat speech/vibration.
    private val recentAlerts = LinkedHashMap<String, RecentAlert>()

    private fun claimAlert(key: String, level: Int): Int? = synchronized(recentAlerts) {
        val now = SystemClock.elapsedRealtime()
        val iterator = recentAlerts.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value.atElapsedMs > DEDUPE_WINDOW_MS) iterator.remove()
        }

        val previous = recentAlerts[key]
        if (previous != null &&
            now - previous.atElapsedMs <= DEDUPE_WINDOW_MS &&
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
        alertLevel: Int = 1
    ): Boolean {
        val key = dedupeKey?.takeIf { it.isNotBlank() }
            ?: (title.trim() + "|" + text.trim())
        val nid = claimAlert(key, alertLevel.coerceIn(0, 2)) ?: return false

        // Speech is independent of POST_NOTIFICATIONS: an alert can still be spoken
        // when Android notification permission has not been granted.
        if (chatAlert) VoiceAlerter.speakChatAlert(c, chatSenderName, chatRiskLevel, chatAnnouncement)
        else VoiceAlerter.speakAlert(c, title, speechText)
        if (Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return true
        // Store a candidate only when a notification with feedback actions can actually be shown.
        if (!feedbackEventId.isNullOrBlank() && !learningText.isNullOrBlank()) {
            LocalFeedbackLearner.recordCandidate(c, feedbackEventId, learningText, feedbackCategory)
        }
        val nm = c.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("scam", "Cảnh báo lừa đảo", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(c, nid, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, "scam") else Notification.Builder(c).setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL)
        b.setSmallIcon(android.R.drawable.ic_dialog_alert).setContentTitle(title).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(pi).setAutoCancel(true)
        if (blockNum != null) {
            val ai = Intent(c, ActionReceiver::class.java).putExtra("num", blockNum).putExtra("nid", nid)
            b.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Chặn số này", PendingIntent.getBroadcast(c, nid, ai, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        if (!feedbackEventId.isNullOrBlank()) {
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
