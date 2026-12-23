package vn.scamshield
import android.Manifest
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast

object Notifier {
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
        learningText: String? = null
    ) {
        // Speech is independent of POST_NOTIFICATIONS: an alert can still be spoken
        // when Android notification permission has not been granted.
        if (chatAlert) VoiceAlerter.speakChatAlert(c, chatSenderName, chatRiskLevel, chatAnnouncement)
        else VoiceAlerter.speakAlert(c, title, speechText)
        if (Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        // Store a candidate only when a notification with feedback actions can actually be shown.
        if (!feedbackEventId.isNullOrBlank() && !learningText.isNullOrBlank()) {
            LocalFeedbackLearner.recordCandidate(c, feedbackEventId, learningText, feedbackCategory)
        }
        val nm = c.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("scam", "Cảnh báo lừa đảo", NotificationManager.IMPORTANCE_HIGH))
        val nid = (System.currentTimeMillis() and 0x7fffffff).toInt()
        val pi = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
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
