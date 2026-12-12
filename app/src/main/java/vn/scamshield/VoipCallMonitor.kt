package vn.scamshield

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Detects call UI/notifications from supported chat apps.
 * It does not read hidden app data or capture audio by itself.
 */
object VoipCallMonitor {
    private const val CHANNEL_ID = "voip_call_assist"

    private val callApps = mapOf(
        "com.zing.zalo" to "Zalo",
        "com.facebook.orca" to "Messenger",
        "com.facebook.mlite" to "Messenger Lite",
        "com.whatsapp" to "WhatsApp",
        "org.telegram.messenger" to "Telegram",
        "com.viber.voip" to "Viber",
        "com.instagram.android" to "Instagram"
    )

    private val activeCalls = ConcurrentHashMap.newKeySet<String>()
    private val callNotificationKeys = ConcurrentHashMap<String, String>()
    private val noCallUiStreak = ConcurrentHashMap<String, Int>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val removalChecks = ConcurrentHashMap<String, Runnable>()

    fun isCallApp(packageName: String): Boolean = callApps.containsKey(packageName)

    fun appName(packageName: String): String = callApps[packageName] ?: "ứng dụng chat"

    fun notificationId(packageName: String): Int =
        0x5200 + (packageName.hashCode() and 0x0FFF)

    private fun normalize(value: String): String {
        val decomposed = Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return decomposed.replace(Regex("\\p{Mn}+"), "")
            .replace('đ', 'd')
            .replace(Regex("[^a-z0-9: ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun containsAny(text: String, terms: Set<String>): Boolean =
        terms.any { text.contains(it) }

    private val hangupLabels = setOf(
        "end call", "hang up", "leave call", "disconnect",
        "ket thuc cuoc goi", "ngat cuoc goi", "gac may", "ket thuc"
    )
    private val audioControlLabels = setOf(
        "mute", "unmute", "speaker", "speakerphone", "loa ngoai",
        "bat loa", "tat loa", "microphone", "mute audio", "tat mic",
        "bat mic", "tat micro", "bat micro"
    )
    private val activePhrases = setOf(
        "in call", "call in progress", "ongoing call",
        "dang trong cuoc goi", "cuoc goi dang dien ra"
    )
    private val endedPhrases = setOf(
        "call ended", "call has ended", "cuoc goi da ket thuc",
        "cuoc goi ket thuc", "da ngat ket noi", "cuoc goi da ngat"
    )
    private val incomingPhrases = setOf(
        "incoming call", "cuoc goi den", "dang goi den",
        "cuoc goi thoai den", "cuoc goi video den"
    )
    private val answerLabels = setOf("answer", "accept", "tra loi", "chap nhan")
    private val declineLabels = setOf("decline", "reject", "ignore", "tu choi", "tu choi cuoc goi")

    fun isCallControlLabel(value: String): Boolean {
        val text = normalize(value)
        return containsAny(text, hangupLabels) || containsAny(text, audioControlLabels)
    }

    /**
     * Screen text is inspected only inside a supported app that the user enabled
     * for Accessibility monitoring. Strong combinations reduce false call detections.
     */
    fun observeScreen(
        context: Context,
        packageName: String,
        visibleText: List<String>,
        hasComposer: Boolean
    ) {
        if (!isCallApp(packageName) || !AppChatMonitor.isEnabled(context, packageName)) return
        val joined = normalize(visibleText.joinToString(" ").take(12000))
        if (containsAny(joined, endedPhrases)) {
            endCall(context, packageName)
            return
        }

        val hasHangup = containsAny(joined, hangupLabels)
        val hasAudioControl = containsAny(joined, audioControlLabels)
        val hasActivePhrase = containsAny(joined, activePhrases)
        val hasTimer = Regex("(?<![0-9])[0-9]{1,2}:[0-5][0-9](?![0-9])").containsMatchIn(joined)
        val activeUi = (hasHangup && (hasTimer || hasAudioControl || hasActivePhrase)) ||
            (hasActivePhrase && hasAudioControl)

        if (activeUi) {
            noCallUiStreak.remove(packageName)
            activateCall(context, packageName)
            return
        }

        // VoIP call notifications may disappear when the user answers. Do not treat
        // notification removal as call termination; instead wait until the app returns
        // to a chat screen with its message composer visible on several consecutive events.
        if (activeCalls.contains(packageName) && hasComposer) {
            val streak = (noCallUiStreak[packageName] ?: 0) + 1
            noCallUiStreak[packageName] = streak
            if (streak >= 3) endCall(context, packageName)
        } else if (activeCalls.contains(packageName)) {
            noCallUiStreak.remove(packageName)
        }
    }

    /** Called from NotificationListenerService; no notification content is uploaded. */
    fun observeNotification(
        context: Context,
        packageName: String,
        notificationKey: String,
        category: String?,
        ongoing: Boolean,
        text: String,
        actionTitles: List<String>
    ) {
        if (!isCallApp(packageName) || !AppChatMonitor.isEnabled(context, packageName)) return
        val joined = normalize((text + " " + actionTitles.joinToString(" ")).take(3000))
        if (containsAny(joined, endedPhrases)) {
            endCall(context, packageName)
            return
        }

        val hasAnswer = actionTitles.any { containsAny(normalize(it), answerLabels) }
        val hasDecline = actionTitles.any { containsAny(normalize(it), declineLabels) }
        val looksIncoming = containsAny(joined, incomingPhrases) || hasAnswer && hasDecline
        val isCallNotification = category == Notification.CATEGORY_CALL ||
            looksIncoming && (hasAnswer || hasDecline)
        if (!isCallNotification) return

        callNotificationKeys[packageName] = notificationKey
        showPrompt(context, packageName, looksIncoming)
        // A notification alone is not enough to start microphone capture.
        // Auto-listening begins only after the call UI itself shows strong active-call cues.
        if (!ongoing && !looksIncoming) return
    }

    fun onNotificationRemoved(context: Context, packageName: String, notificationKey: String) {
        if (!isCallApp(packageName) || callNotificationKeys[packageName] != notificationKey) return

        // Android commonly removes an incoming-call notification immediately after
        // answering. Give Accessibility time to observe the active call UI before
        // concluding that the incoming call was declined.
        removalChecks.remove(packageName)?.let(mainHandler::removeCallbacks)
        val check = Runnable {
            removalChecks.remove(packageName)
            if (!activeCalls.contains(packageName) &&
                callNotificationKeys.remove(packageName, notificationKey)
            ) {
                context.getSystemService(NotificationManager::class.java)
                    .cancel(notificationId(packageName))
            }
        }
        removalChecks[packageName] = check
        mainHandler.postDelayed(check, 15000L)
    }

    private fun activateCall(context: Context, packageName: String) {
        val firstDetection = activeCalls.add(packageName)
        if (!firstDetection) return
        removalChecks.remove(packageName)?.let(mainHandler::removeCallbacks)
        context.getSystemService(NotificationManager::class.java)
            .cancel(notificationId(packageName))

        if (ListenService.isAutoCallModeEnabled(context) &&
            ListenService.serviceAlive &&
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            ListenService.onVoipCallDetected(context, packageName)
        } else {
            showPrompt(context, packageName, incoming = false)
        }
    }

    fun onUserStartedListening(context: Context, packageName: String) {
        if (!isCallApp(packageName) || !AppChatMonitor.isEnabled(context, packageName)) return
        activeCalls.add(packageName)
        removalChecks.remove(packageName)?.let(mainHandler::removeCallbacks)
        context.getSystemService(NotificationManager::class.java).cancel(notificationId(packageName))
    }

    private fun endCall(context: Context, packageName: String) {
        val wasActive = activeCalls.remove(packageName)
        removalChecks.remove(packageName)?.let(mainHandler::removeCallbacks)
        noCallUiStreak.remove(packageName)
        val notificationKey = callNotificationKeys.remove(packageName)
        context.getSystemService(NotificationManager::class.java)
            .cancel(notificationId(packageName))
        // A listener may have been started from a ringing-call notification before the
        // Accessibility tree reports an active call, so the notification key also anchors stop.
        if (wasActive || notificationKey != null) {
            ListenService.onVoipCallEnded(context, packageName)
        }
    }

    private fun showPrompt(context: Context, packageName: String, incoming: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Nút nghe cuộc gọi ứng dụng",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Hiển thị nút bật nghe khi phát hiện giao diện cuộc gọi trong ứng dụng chat."
                }
            )
        }

        val intent = Intent(context, VoipCallActionReceiver::class.java)
            .setAction(VoipCallActionReceiver.ACTION_START)
            .putExtra(VoipCallActionReceiver.EXTRA_PACKAGE, packageName)
        val requestCode = notificationId(packageName)
        val action = PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cloudReady = ListenService.isCloudAiEnabled(context) &&
            Store.str(context, "token").isNotBlank()
        val actionLabel = if (cloudReady) "Bật nghe & gửi AI" else "Bật nghe tại máy"
        val body = if (incoming) {
            "Sau khi bắt máy, chạm nút bên dưới để nghe qua micro. Bật loa ngoài để nhận rõ lời thoại."
        } else {
            "Chạm nút bên dưới để ScamShield nhận dạng lời thoại qua micro. Chỉ gửi transcript lên server khi bạn đã bật đồng ý riêng."
        }

        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context).setPriority(Notification.PRIORITY_HIGH)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("ScamShield phát hiện cuộc gọi trên " + appName(packageName))
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setCategory(Notification.CATEGORY_CALL)
            .setPriority(Notification.PRIORITY_HIGH)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .addAction(android.R.drawable.ic_btn_speak_now, actionLabel, action)
            .build()
        manager.notify(notificationId(packageName), notification)
    }
}
