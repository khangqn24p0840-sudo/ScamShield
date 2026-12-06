package vn.scamshield

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import java.util.LinkedHashMap
import java.util.Locale

/**
 * Speaks short Vietnamese security announcements for actual ScamShield alerts.
 * It deliberately does not read the sender's message aloud.
 */
object VoiceAlerter {
    private val lock = Any()
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pendingAnnouncement: String? = null
    private val recentCategories = LinkedHashMap<String, Long>()

    fun speakAlert(context: Context, title: String) {
        val normalizedTitle = title.lowercase(Locale.ROOT)
        val (category, announcement) = when {
            normalizedTitle.contains("đã chặn cuộc gọi") -> {
                "blocked" to "ScamShield đã chặn một cuộc gọi từ số nằm trong danh sách chặn."
            }
            normalizedTitle.contains("lừa đảo") || normalizedTitle.contains("nguy hiểm") -> {
                "danger" to "Cảnh báo nguy hiểm! ScamShield phát hiện dấu hiệu lừa đảo. Hãy dừng lại, không chuyển tiền và không cung cấp mã OTP."
            }
            normalizedTitle.contains("đáng ngờ") || normalizedTitle.contains("thao túng") -> {
                "suspicious" to "Cảnh báo! ScamShield phát hiện dấu hiệu đáng ngờ. Hãy dừng lại và kiểm chứng độc lập trước khi làm theo."
            }
            normalizedTitle.contains("số lạ") -> {
                "unknown" to "Cảnh báo! Có số lạ đang liên hệ với bạn. Không cung cấp mã OTP và không chuyển tiền theo yêu cầu qua điện thoại."
            }
            else -> return
        }

        synchronized(lock) {
            val now = System.currentTimeMillis()
            val iterator = recentCategories.entries.iterator()
            while (iterator.hasNext()) {
                if (now - iterator.next().value > 60_000L) iterator.remove()
            }
            val last = recentCategories[category] ?: 0L
            // Gộp cảnh báo cùng loại trong 10 giây để tránh đọc lặp khi có nhiều tin đến liên tiếp.
            if (now - last < 10_000L) return
            recentCategories[category] = now
            while (recentCategories.size > 20) {
                val oldest = recentCategories.entries.iterator()
                if (oldest.hasNext()) {
                    oldest.next()
                    oldest.remove()
                } else break
            }

            if (ready) {
                speakNow(announcement)
            } else {
                // Keep the most serious announcement if several arrive during TTS startup.
                if (pendingAnnouncement == null || category == "danger") {
                    pendingAnnouncement = announcement
                }
                if (tts == null) initialize(context.applicationContext)
            }
        }
    }

    private fun initialize(context: Context) {
        val instance = TextToSpeech(context) { status ->
            synchronized(lock) {
                val engine = tts ?: return@synchronized
                if (status != TextToSpeech.SUCCESS) {
                    engine.shutdown()
                    tts = null
                    ready = false
                    pendingAnnouncement = null
                    return@synchronized
                }

                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )

                var language = engine.setLanguage(Locale("vi", "VN"))
                if (language == TextToSpeech.LANG_MISSING_DATA ||
                    language == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    language = engine.setLanguage(Locale("vi"))
                }
                if (language == TextToSpeech.LANG_MISSING_DATA ||
                    language == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    // Do not unexpectedly read a Vietnamese warning in another language.
                    engine.shutdown()
                    tts = null
                    ready = false
                    pendingAnnouncement = null
                    return@synchronized
                }

                engine.setSpeechRate(0.96f)
                engine.setPitch(1.0f)
                ready = true
                pendingAnnouncement?.let { announcement ->
                    pendingAnnouncement = null
                    speakNow(announcement)
                }
            }
        }
        tts = instance
    }

    private fun speakNow(announcement: String) {
        val engine = tts ?: return
        val utteranceId = "scamshield-alert-${System.nanoTime()}"
        engine.speak(
            announcement,
            TextToSpeech.QUEUE_ADD,
            null,
            utteranceId
        )
    }
}
