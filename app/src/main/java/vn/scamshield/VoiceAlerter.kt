package vn.scamshield

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Phát thông báo an toàn tiếng Việt qua TTS.
 * Không đọc nguyên văn nội dung tin nhắn hoặc cuộc trò chuyện riêng tư.
 */
object VoiceAlerter {
    private const val TAG = "ScamShieldTTS"
    private const val CATEGORY_COOLDOWN_MS = 8_000L
    private const val CHAT_BATCH_WINDOW_MS = 1_400L
    private const val UTTERANCE_TIMEOUT_MS = 18_000L
    private const val VOICE_PREFS = "shield"
    private const val VOICE_ENABLED_KEY = "voice_alert_enabled"

    private val enabledListeners = CopyOnWriteArraySet<(Boolean) -> Unit>()

    fun addEnabledListener(listener: (Boolean) -> Unit) {
        enabledListeners.add(listener)
    }

    fun removeEnabledListener(listener: (Boolean) -> Unit) {
        enabledListeners.remove(listener)
    }

    /** Mặc định bật để giữ hành vi cũ; người dùng có thể tắt riêng giọng đọc. */
    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(VOICE_PREFS, Context.MODE_PRIVATE)
            .getBoolean(VOICE_ENABLED_KEY, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(VOICE_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(VOICE_ENABLED_KEY, enabled).apply()
        synchronized(lock) {
            appContext = context.applicationContext
            if (enabled) {
                beginInitializationLocked()
            } else {
                // OFF cancels chat batches, queued announcements and active TTS immediately.
                clearPendingChatLocked()
                pendingAnnouncement = null
                pendingPriority = -1
                activeUtteranceId = null
                speakingUntilElapsedMs = 0L
                focusReleaseTask?.let(mainHandler::removeCallbacks)
                focusReleaseTask = null
                try {
                    tts?.stop()
                } catch (error: Exception) {
                    Log.w(TAG, "Could not stop TTS after voice alerts were disabled", error)
                }
                releaseAudioFocusLocked()
                statusMessage = "Giọng cảnh báo đang tắt"
            }
        }
        enabledListeners.forEach { listener ->
            runCatching { listener(enabled) }
                .onFailure { Log.w(TAG, "Voice preference listener failed", it) }
        }
    }

    private fun clearPendingChatLocked() {
        chatFlushTask?.let(mainHandler::removeCallbacks)
        chatFlushTask = null
        pendingChatCount = 0
        pendingChatDanger = false
        pendingChatSenders.clear()
        pendingChatAnnouncements.clear()
    }

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recentCategories = LinkedHashMap<String, Long>()
    private val pendingChatSenders = LinkedHashSet<String>()
    private val pendingChatAnnouncements = LinkedHashSet<String>()
    private var pendingChatCount = 0
    private var pendingChatDanger = false
    private var chatFlushTask: Runnable? = null

    private var appContext: Context? = null
    private var tts: TextToSpeech? = null
    private var ready = false
    private var initializing = false
    @Volatile private var statusMessage = "Chưa khởi tạo bộ đọc tiếng Việt"
    private val attemptedEngines = LinkedHashSet<String>()
    private var pendingAnnouncement: String? = null
    private var pendingPriority = -1

    private var audioManager: AudioManager? = null
    // Kept as Any so API 24-25 can load this class without resolving AudioFocusRequest.
    private var audioFocusRequest: Any? = null
    private var activeUtteranceId: String? = null
    private var focusReleaseTask: Runnable? = null
    @Volatile private var speakingUntilElapsedMs = 0L

    /** Prevent call ASR from transcribing ScamShield's own spoken warning. */
    fun isSpeakingOrCoolingDown(): Boolean =
        SystemClock.elapsedRealtime() < speakingUntilElapsedMs

    private val legacyFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            Log.d(TAG, "Audio focus lost while speaking an alert")
        }
    }

    /** Khởi tạo TTS khi ứng dụng khởi động, thay vì đợi tới lúc BroadcastReceiver sắp kết thúc. */
    fun warmUp(context: Context) {
        synchronized(lock) {
            appContext = context.applicationContext
            if (isEnabled(context)) beginInitializationLocked()
            else statusMessage = "Giọng cảnh báo đang tắt"
        }
    }

    /** Trạng thái TTS để giao diện giải thích khi bộ đọc chưa sẵn sàng. */
    fun statusText(): String = statusMessage

    /**
     * Gom cảnh báo chat trong một cửa sổ ngắn. Chỉ đọc tên người gửi khi Accessibility
     * lấy được nhãn tên hiển thị rõ ràng; không đọc nội dung tin nhắn.
     */
    fun speakChatAlert(context: Context, senderName: String?, riskLevel: Int, announcement: String?) {
        if (!isEnabled(context)) return
        if (!ScreenState.isScreenOn(context)) {
            Log.i(TAG, "Voice alert skipped because screen is off")
            return
        }
        synchronized(lock) {
            if (!isEnabled(context)) return
            appContext = context.applicationContext
            pendingChatCount = (pendingChatCount + 1).coerceAtMost(99)
            if (riskLevel >= 2) pendingChatDanger = true
            announcement?.trim()?.takeIf { it.isNotBlank() }?.let {
                if (pendingChatAnnouncements.size < 3) pendingChatAnnouncements.add(it.take(260))
            }
            val safeName = senderName?.trim()
                ?.replace(Regex("\\s+"), " ")
                ?.takeIf { it.length in 2..40 && it.none(Char::isISOControl) }
            if (!safeName.isNullOrBlank() && pendingChatSenders.size < 3) {
                pendingChatSenders.add(safeName)
            }

            chatFlushTask?.let(mainHandler::removeCallbacks)
            val task = Runnable { flushChatAlerts() }
            chatFlushTask = task
            mainHandler.postDelayed(task, CHAT_BATCH_WINDOW_MS)
        }
    }

    private fun flushChatAlerts() {
        synchronized(lock) {
            val context = appContext
            if (context != null && !isEnabled(context)) {
                clearPendingChatLocked()
                return
            }
            if (pendingChatCount == 0) return
            // Do not cut off another safety announcement. Wait until it finishes.
            if (activeUtteranceId != null) {
                val retry = Runnable { flushChatAlerts() }
                chatFlushTask = retry
                mainHandler.postDelayed(retry, 900L)
                return
            }

            val count = pendingChatCount
            val danger = pendingChatDanger
            val senders = pendingChatSenders.toList()
            val warnings = pendingChatAnnouncements.toList()
            pendingChatCount = 0
            pendingChatDanger = false
            pendingChatSenders.clear()
            pendingChatAnnouncements.clear()
            chatFlushTask = null

            val senderPart = when {
                senders.size == 1 -> " Tin nhắn hiển thị từ " + senders.first() + "."
                senders.size > 1 -> " Các tên người gửi hiển thị gồm " +
                    senders.joinToString(", ") + "."
                else -> " Chưa xác định được tên người gửi."
            }
            val warningPart = when {
                warnings.size == 1 -> warnings.first()
                warnings.size > 1 -> warnings.take(2).joinToString(" Tiếp theo: ")
                else -> "ScamShield phát hiện dấu hiệu đáng ngờ. Hãy tạm dừng và xác minh yêu cầu qua kênh chính thức."
            }
            val countPart = if (count > 1) " Có nhiều tin nhắn cần chú ý." else ""
            val announcement = (if (danger) "Cảnh báo nguy hiểm! " else "Cảnh báo! ") +
                warningPart + senderPart + countPart
            val title = if (danger) "ScamShield phát hiện dấu hiệu lừa đảo"
                else "ScamShield phát hiện dấu hiệu đáng ngờ"
            speakAlert(appContext ?: return, title, announcement)
        }
    }

    fun speakAlert(context: Context, title: String, customAnnouncement: String? = null) {
        if (!isEnabled(context)) return
        if (!ScreenState.isScreenOn(context)) {
            Log.i(TAG, "Voice alert skipped because screen is off")
            return
        }
        val normalizedTitle = title.lowercase(Locale.ROOT)
        val defaultMessage = when {
            normalizedTitle.contains("đã chặn cuộc gọi") -> {
                "blocked" to "ScamShield đã chặn một cuộc gọi nằm trong danh sách chặn. Hãy tiếp tục cảnh giác."
            }
            normalizedTitle.contains("lừa đảo") ||
                normalizedTitle.contains("nguy hiểm") -> {
                "danger" to "Cảnh báo nguy hiểm! ScamShield phát hiện dấu hiệu lừa đảo. Hãy tạm dừng và xác minh yêu cầu qua kênh chính thức."
            }
            normalizedTitle.contains("đáng ngờ") ||
                normalizedTitle.contains("thao túng") -> {
                "suspicious" to "Cảnh báo! ScamShield phát hiện dấu hiệu đáng ngờ. Hãy dừng lại và kiểm chứng độc lập trước khi làm theo."
            }
            normalizedTitle.contains("số lạ") -> {
                "unknown" to "Cảnh báo! Có số lạ đang liên hệ với bạn. Hãy xác minh danh tính qua kênh chính thức trước khi làm theo yêu cầu."
            }
            normalizedTitle.contains("lỗi nhận dạng") ||
                normalizedTitle.contains("microphone") ||
                normalizedTitle.contains("micro") -> {
                "service" to "ScamShield đang gặp vấn đề khi nghe hoặc nhận dạng giọng nói. Hãy kiểm tra quyền micro và dịch vụ nhận dạng."
            }
            else -> {
                "general" to "Cảnh báo từ ScamShield. Hãy tạm dừng và kiểm tra kỹ thông tin trước khi thực hiện yêu cầu."
            }
        }
        val (defaultCategory, defaultAnnouncement) = defaultMessage
        val category = if (!customAnnouncement.isNullOrBlank()) "chat_" + customAnnouncement.hashCode() else defaultCategory
        val announcement = customAnnouncement?.trim()?.takeIf { it.isNotBlank() }
            ?: defaultAnnouncement

        synchronized(lock) {
            if (!isEnabled(context)) return
            appContext = context.applicationContext
            val now = System.currentTimeMillis()
            val iterator = recentCategories.entries.iterator()
            while (iterator.hasNext()) {
                if (now - iterator.next().value > 60_000L) iterator.remove()
            }

            val last = recentCategories[category] ?: 0L
            if (now - last < CATEGORY_COOLDOWN_MS) {
                Log.d(TAG, "Speech alert throttled: " + category)
                return
            }
            recentCategories[category] = now
            while (recentCategories.size > 32) {
                val oldest = recentCategories.entries.iterator()
                if (oldest.hasNext()) {
                    oldest.next()
                    oldest.remove()
                } else break
            }

            val priority = priorityOf(category)
            if (!ready || tts == null) {
                if (priority >= pendingPriority) {
                    pendingAnnouncement = announcement
                    pendingPriority = priority
                }
                beginInitializationLocked()
            } else {
                mainHandler.post {
                    synchronized(lock) {
                        if (ready && tts != null) {
                            speakNowLocked(announcement)
                        } else if (priority >= pendingPriority) {
                            pendingAnnouncement = announcement
                            pendingPriority = priority
                            beginInitializationLocked()
                        }
                    }
                }
            }
        }
    }

    /** Stop any ongoing/pending speech immediately when the display turns off. */
    fun onScreenTurnedOff() {
        synchronized(lock) {
            clearPendingChatLocked()
            pendingAnnouncement = null
            pendingPriority = -1
            activeUtteranceId = null
            speakingUntilElapsedMs = 0L
            focusReleaseTask?.let(mainHandler::removeCallbacks)
            focusReleaseTask = null
            try {
                tts?.stop()
            } catch (error: Exception) {
                Log.w(TAG, "Could not stop speech after screen turned off", error)
            }
            releaseAudioFocusLocked()
        }
    }

    private fun priorityOf(category: String): Int = when {
        category.startsWith("chat_") -> 4
        category == "danger" -> 5
        category == "blocked" || category == "previously_flagged" -> 4
        category == "suspicious" -> 3
        category == "unknown" -> 2
        category == "service" -> 1
        else -> 0
    }

    private fun beginInitializationLocked() {
        if (ready || initializing || tts != null) return
        initializing = true
        attemptedEngines.clear()
        statusMessage = "Đang khởi tạo bộ đọc tiếng Việt…"
        mainHandler.post { initializeTts(null) }
    }

    private fun initializeTts(engineName: String?) {
        val context = synchronized(lock) { appContext }
        if (context == null) {
            synchronized(lock) { initializing = false }
            Log.e(TAG, "Cannot initialize TTS without application context")
            return
        }

        try {
            val created = if (engineName.isNullOrBlank()) {
                TextToSpeech(context.applicationContext) { status ->
                    mainHandler.post { completeInitialization(status, null) }
                }
            } else {
                synchronized(lock) { attemptedEngines.add(engineName) }
                TextToSpeech(context.applicationContext, { status ->
                    mainHandler.post { completeInitialization(status, engineName) }
                }, engineName)
            }
            synchronized(lock) {
                tts?.takeIf { it !== created }?.shutdown()
                tts = created
            }
            Log.i(TAG, "TextToSpeech engine binding started")
        } catch (error: Exception) {
            synchronized(lock) {
                initializing = false
                ready = false
                tts = null
            }
            statusMessage = "Không thể khởi tạo dịch vụ đọc văn bản trên Android."
            Log.e(TAG, "Could not bind TextToSpeech engine", error)
        }
    }

    private fun completeInitialization(status: Int, requestedEngineName: String?) {
        synchronized(lock) {
            val engine = tts
            if (engine == null) {
                initializing = false
                Log.e(TAG, "TTS initialization callback arrived without an engine")
                return
            }

            if (status != TextToSpeech.SUCCESS) {
                if (tryNextVietnameseEngineLocked(engine, requestedEngineName)) return
                initializing = false
                ready = false
                tts = null
                engine.shutdown()
                statusMessage = "Không khởi động được bộ đọc mặc định hoặc các engine thay thế."
                Log.e(TAG, "TextToSpeech initialization failed: " + status)
                return
            }

            try {
                val attributesResult = engine.setAudioAttributes(speechAudioAttributes())
                if (attributesResult != TextToSpeech.SUCCESS) {
                    Log.w(TAG, "TTS engine did not accept speech audio attributes")
                }

                val activeEngineName = requestedEngineName ?: engine.defaultEngine
                Log.i(TAG, "TTS engine=$activeEngineName; các engine đã cài=${engine.engines.map { it.name }}")
                var languageResult = engine.setLanguage(Locale("vi", "VN"))
                if (languageResult < TextToSpeech.LANG_AVAILABLE) {
                    languageResult = engine.setLanguage(Locale("vi"))
                }
                if (languageResult < TextToSpeech.LANG_AVAILABLE) {
                    if (tryNextVietnameseEngineLocked(engine, requestedEngineName)) return
                    initializing = false
                    ready = false
                    tts = null
                    engine.shutdown()
                    statusMessage = "Không có engine TTS nào đã cài hỗ trợ tiếng Việt. Hãy cài dữ liệu giọng Việt trong cài đặt TTS."
                    Log.e(TAG, "Vietnamese TTS voice is not installed or supported")
                    return
                }

                engine.setSpeechRate(0.94f)
                engine.setPitch(1.0f)
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String) {
                        Log.i(TAG, "Speech started: " + utteranceId)
                    }

                    override fun onDone(utteranceId: String) {
                        finishUtterance(utteranceId, null)
                    }

                    override fun onError(utteranceId: String) {
                        finishUtterance(utteranceId, "TTS engine returned an utterance error")
                    }

                    override fun onStop(utteranceId: String, interrupted: Boolean) {
                        finishUtterance(
                            utteranceId,
                            if (interrupted) "Speech interrupted" else null
                        )
                    }
                })

                ready = true
                initializing = false
                if (appContext?.let { isEnabled(it) } == false) {
                    pendingAnnouncement = null
                    pendingPriority = -1
                    clearPendingChatLocked()
                    statusMessage = "Giọng cảnh báo đang tắt"
                    return
                }
                statusMessage = "Sẵn sàng đọc tiếng Việt bằng ${activeEngineName ?: "engine mặc định"}."
                Log.i(TAG, "Vietnamese TextToSpeech is ready; languageResult=$languageResult")
                val pending = pendingAnnouncement
                pendingAnnouncement = null
                pendingPriority = -1
                if (pending != null) {
                    speakNowLocked(pending)
                } else {
                    Unit
                }
            } catch (error: Exception) {
                initializing = false
                ready = false
                tts = null
                engine.shutdown()
                statusMessage = "Không cấu hình được giọng đọc tiếng Việt."
                Log.e(TAG, "Failed to configure Vietnamese TextToSpeech", error)
            }
        }
    }

    /**
     * Thử engine khác nếu engine mặc định không có giọng Việt; ưu tiên Google TTS nếu đã cài.
     * Chỉ dùng engine có sẵn trên thiết bị, không tải hay gửi dữ liệu ra ngoài.
     */
    private fun tryNextVietnameseEngineLocked(
        currentEngine: TextToSpeech,
        requestedEngineName: String?
    ): Boolean {
        val currentName = requestedEngineName ?: currentEngine.defaultEngine
        if (!currentName.isNullOrBlank()) attemptedEngines.add(currentName)
        val names = runCatching { currentEngine.engines.map { it.name } }.getOrDefault(emptyList())
        val next = names
            .filter { it.isNotBlank() && it !in attemptedEngines }
            .sortedBy {
                when {
                    it.contains("google", ignoreCase = true) -> 0
                    it.contains("samsung", ignoreCase = true) -> 1
                    else -> 2
                }
            }
            .firstOrNull() ?: return false

        return try {
            Log.w(TAG, "Engine $currentName không hỗ trợ tiếng Việt; thử $next")
            statusMessage = "Engine hiện tại thiếu tiếng Việt; đang thử engine khác…"
            currentEngine.shutdown()
            if (tts === currentEngine) tts = null
            initializing = true
            initializeTts(next)
            true
        } catch (error: Exception) {
            Log.e(TAG, "Không thể chuyển sang TTS engine $next", error)
            false
        }
    }
    /**
     * Dùng luồng Media cho lời cảnh báo để âm lượng đa phương tiện điều khiển
     * được giọng nói nhất quán trên Android và các máy Samsung.
     */
    private fun speechAudioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    private fun requestAudioFocusLocked() {
        val context = appContext ?: return
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audioManager = manager

        val result = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
                    .setAudioAttributes(speechAudioAttributes())
                    .setOnAudioFocusChangeListener(legacyFocusListener, mainHandler)
                    .setAcceptsDelayedFocusGain(false)
                    .build()
                audioFocusRequest = request
                manager.requestAudioFocus(request)
            } else {
                @Suppress("DEPRECATION")
                manager.requestAudioFocus(
                    legacyFocusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
            }
        } catch (error: Exception) {
            Log.w(TAG, "Audio focus request failed; still attempting the safety announcement", error)
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }

        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Log.w(TAG, "Audio focus not granted (result=" + result + "); attempting TTS anyway")
        }
        if (manager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
            Log.w(TAG, "Media volume is zero; increase media volume to hear voice warnings")
        }
    }

    private fun speakNowLocked(announcement: String) {
        val context = appContext
        if (context != null && !isEnabled(context)) return
        val engine = tts
        if (!ready || engine == null) {
            pendingAnnouncement = announcement
            pendingPriority = maxOf(pendingPriority, 0)
            beginInitializationLocked()
            return
        }

        releaseAudioFocusLocked()
        try {
            engine.stop()
        } catch (_: Exception) {
        }
        requestAudioFocusLocked()

        val utteranceId = "scamshield-alert-" + System.nanoTime()
        activeUtteranceId = utteranceId
        speakingUntilElapsedMs = Long.MAX_VALUE
        statusMessage = "Đang phát cảnh báo bằng giọng nói…"
        val result = try {
            engine.speak(
                announcement,
                TextToSpeech.QUEUE_FLUSH,
                Bundle(),
                utteranceId
            )
        } catch (error: Exception) {
            Log.e(TAG, "TextToSpeech.speak threw an exception", error)
            TextToSpeech.ERROR
        }

        if (result != TextToSpeech.SUCCESS) {
            statusMessage = "Android từ chối phát giọng đọc (mã $result)."
            Log.e(TAG, "TextToSpeech.speak returned error: " + result)
            activeUtteranceId = null
            speakingUntilElapsedMs = 0L
            releaseAudioFocusLocked()
            return
        }

        focusReleaseTask?.let(mainHandler::removeCallbacks)
        val timeout = Runnable {
            synchronized(lock) {
                if (activeUtteranceId == utteranceId) {
                    Log.w(TAG, "TTS callback timed out; releasing audio focus")
                    activeUtteranceId = null
                    speakingUntilElapsedMs = SystemClock.elapsedRealtime() + 5_000L
                    releaseAudioFocusLocked()
                }
            }
        }
        focusReleaseTask = timeout
        mainHandler.postDelayed(timeout, UTTERANCE_TIMEOUT_MS)
    }

    private fun finishUtterance(utteranceId: String, error: String?) {
        mainHandler.post {
            synchronized(lock) {
                if (activeUtteranceId != utteranceId) return@synchronized
                if (error != null) {
                    statusMessage = "Phát giọng đọc thất bại: $error"
                    Log.e(TAG, error + ": " + utteranceId)
                } else if (ready) {
                    statusMessage = "Sẵn sàng đọc tiếng Việt."
                }
                activeUtteranceId = null
                speakingUntilElapsedMs = SystemClock.elapsedRealtime() + 5_000L
                releaseAudioFocusLocked()
            }
        }
    }

    private fun releaseAudioFocusLocked() {
        focusReleaseTask?.let(mainHandler::removeCallbacks)
        focusReleaseTask = null
        val manager = audioManager
        if (manager != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val request = audioFocusRequest as? AudioFocusRequest
                    if (request != null) manager.abandonAudioFocusRequest(request)
                } else {
                    @Suppress("DEPRECATION")
                    manager.abandonAudioFocus(legacyFocusListener)
                }
            } catch (error: Exception) {
                Log.w(TAG, "Could not release audio focus", error)
            }
        }
        audioFocusRequest = null
        audioManager = null
    }
}
