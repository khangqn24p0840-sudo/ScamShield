package vn.scamshield

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/**
 * Vietnamese spoken warnings shared by every alert source.
 * It speaks short generic safety messages rather than reading private SMS/chat contents aloud.
 */
object AlertSpeech {
    private const val TAG = "ScamShieldVoice"
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var engine: TextToSpeech? = null
    @Volatile private var ready = false
    private var initializationRequested = false
    private var pendingText: String? = null
    private var lastText = ""
    private var lastSpokenAt = 0L

    fun init(context: Context) {
        synchronized(lock) {
            if (initializationRequested) return
            initializationRequested = true
        }

        val created = TextToSpeech(context.applicationContext) { status ->
            // Post to the main thread so the TextToSpeech instance has been assigned first.
            mainHandler.post { onInitialized(status) }
        }

        synchronized(lock) {
            engine = created
        }
    }

    fun speakAlert(
        context: Context,
        title: String,
        detail: String = "",
        overrideText: String? = null
    ) {
        val spokenText = overrideText?.trim()?.takeIf { it.isNotBlank() }
            ?: defaultWarning(title, detail)
        speak(context, spokenText)
    }

    private fun defaultWarning(title: String, detail: String): String {
        val value = (title + " " + detail).lowercase(Locale.ROOT)
        return when {
            value.contains("đã từng có dấu hiệu") || value.contains("đã có dấu hiệu lừa đảo trước đó") ->
                "Cảnh báo ScamShield. Liên hệ này đã từng có dấu hiệu lừa đảo. Xin bạn hãy cẩn trọng."
            value.contains("số lạ") || value.contains("số nước ngoài") ->
                "ScamShield cảnh báo. Có cuộc gọi từ số lạ. Hãy thận trọng và không cung cấp thông tin cá nhân."
            value.contains("lừa đảo") || value.contains("nguy hiểm") || value.contains("rủi ro cao") ->
                "Cảnh báo ScamShield. Phát hiện dấu hiệu lừa đảo. Hãy dừng lại và kiểm chứng trước khi chuyển tiền hoặc cung cấp mã xác thực."
            else ->
                "ScamShield cảnh báo. Có dấu hiệu đáng ngờ. Xin bạn hãy cẩn trọng và kiểm chứng thông tin."
        }
    }

    private fun speak(context: Context, text: String) {
        val message = text.replace(Regex("\\s+"), " ").trim().take(260)
        if (message.isBlank()) return

        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            // Avoid repeating the exact same phrase when multiple listeners report one event.
            if (message == lastText && now - lastSpokenAt < 8_000L) return
            lastText = message
            lastSpokenAt = now

            if (engine == null && !initializationRequested) {
                // init() creates the engine outside this lock.
                mainHandler.post { init(context) }
            }

            val current = engine
            if (ready && current != null) {
                current.stop()
                current.speak(
                    message,
                    TextToSpeech.QUEUE_FLUSH,
                    null,
                    "scamshield-alert-${now}"
                )
            } else {
                // Keep only the newest warning while the voice engine is starting.
                pendingText = message
            }
        }
    }

    private fun onInitialized(status: Int) {
        synchronized(lock) {
            val current = engine ?: return
            if (status != TextToSpeech.SUCCESS) {
                ready = false
                Log.w(TAG, "Text-to-speech engine initialization failed: $status")
                return
            }

            current.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            current.setSpeechRate(0.98f)

            var languageStatus = current.setLanguage(Locale("vi", "VN"))
            if (languageStatus < TextToSpeech.LANG_AVAILABLE) {
                languageStatus = current.setLanguage(Locale("vi"))
            }
            ready = languageStatus >= TextToSpeech.LANG_AVAILABLE
            if (!ready) {
                Log.w(TAG, "Vietnamese voice data is unavailable on this device")
                pendingText = null
                return
            }

            pendingText?.let { queued ->
                current.speak(
                    queued,
                    TextToSpeech.QUEUE_FLUSH,
                    null,
                    "scamshield-alert-${SystemClock.elapsedRealtime()}"
                )
            }
            pendingText = null
        }
    }
}
