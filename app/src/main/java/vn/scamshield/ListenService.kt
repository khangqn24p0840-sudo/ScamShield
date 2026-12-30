package vn.scamshield

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.telephony.TelephonyManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import androidx.core.content.ContextCompat

/**
 * Theo dõi cuộc gọi sau khi người dùng chủ động bật chế độ tự động.
 *
 * Dịch vụ microphone được khởi chạy khi Activity còn hiển thị để tuân thủ
 * giới hạn while-in-use trên Android mới. Khi chờ cuộc gọi, dịch vụ không mở
 * recognizer và không thu âm. Chỉ khi cuộc gọi chuyển sang OFFHOOK mới nghe.
 *
 * Âm thanh đầu bên kia chỉ có thể được nhận qua micro khi người dùng bật loa ngoài;
 * ứng dụng thông thường không được đọc trực tiếp luồng âm thanh cuộc gọi hệ thống.
 */
class ListenService : Service() {
    companion object {
        private const val TAG = "ScamShieldCallListen"
        private const val PREFS = "scamshield_call_listen"
        private const val KEY_AUTO_ENABLED = "auto_call_listen_enabled"
        private const val KEY_CALL_AI_ENABLED = "call_ai_server_enabled"
        private const val CHANNEL_ID = "listen"
        private const val NOTIFICATION_ID = 7

        private const val ACTION_MANUAL_START = "vn.scamshield.action.MANUAL_LISTEN_START"
        private const val ACTION_AUTO_ARM = "vn.scamshield.action.AUTO_LISTEN_ARM"
        private const val ACTION_STOP_ALL = "vn.scamshield.action.LISTEN_STOP_ALL"
        private const val ACTION_PHONE_STATE = "android.intent.action.PHONE_STATE"

        @Volatile var running = false
            private set
        @Volatile var serviceAlive = false
            private set

        fun isAutoCallModeEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_ENABLED, false)

        fun isCloudAiEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_CALL_AI_ENABLED, false)

        fun setCloudAiEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_CALL_AI_ENABLED, enabled).apply()
        }

        /** Chỉ gọi từ thao tác trực tiếp trong Activity đang hiển thị. */
        fun startManual(context: Context) {
            val intent = Intent(context, ListenService::class.java).setAction(ACTION_MANUAL_START)
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        /** Bật trước một lần; dịch vụ chờ cuộc gọi với thông báo thường trực. */
        fun armAutoCallMonitor(context: Context) {
            val intent = Intent(context, ListenService::class.java).setAction(ACTION_AUTO_ARM)
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        fun stopAll(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO_ENABLED, false).apply()
            context.stopService(Intent(context, ListenService::class.java))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val recognitionLock = Any()
    private var voskModel: Model? = null
    private var voskRecognizer: Recognizer? = null
    private var voskSpeechService: SpeechService? = null
    private var voskAudioRecord: AudioRecord? = null
    private var audioRecordingCallback: AudioManager.AudioRecordingCallback? = null
    @Volatile private var audioInputSilenced: Boolean? = null
    @Volatile private var speechRecognizedSinceStart = false

    private data class VoskResources(
        val speechService: SpeechService?,
        val recognizer: Recognizer?,
        val model: Model?,
        val audioRecord: AudioRecord?,
        val audioCallback: AudioManager.AudioRecordingCallback?
    )
    private var recognitionGeneration = 0
    private var recognitionStarting = false
    private var lastPartialAnalysisAt = 0L
    private var lastFinalTranscriptSegment = ""
    private var lastFinalTranscriptAt = 0L
    private var autoCallMode = false
    private var manualMode = false
    private var callWasActive = false
    private var receiverRegistered = false
    private var transcriptBuffer = ""
    private var bestRiskLevel = 0

    // Chỉ gửi bản chép lời (không gửi audio) sau khi người dùng bật riêng tùy chọn AI.
    private val aiCallMessages = mutableListOf<JSONObject>()
    private var aiUploadTask: Runnable? = null
    private var aiRequestInFlight = false
    private var aiSubmittedLatestTimestamp = 0L
    private var aiUploadDirty = false
    private var aiBestRiskLevel = 0
    private var aiLastAlertAt = 0L
    private var aiLastSegmentFingerprint = ""
    private var aiMemory = JSONObject()

    private val phoneStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_PHONE_STATE) return
            val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
            handlePhoneState(state)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        serviceAlive = true
        registerPhoneStateReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_AUTO_ARM -> {
                autoCallMode = true
                manualMode = false
                getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_AUTO_ENABLED, true).apply()
                startAsForeground("Đang chờ cuộc gọi. Micro chỉ hoạt động khi cuộc gọi kết nối.")
                if (currentCallState() == TelephonyManager.CALL_STATE_OFFHOOK) {
                    handlePhoneState(TelephonyManager.EXTRA_STATE_OFFHOOK)
                } else {
                    stopRecognition()
                    updateForegroundNotification("Đã bật tự động nghe. Khi bắt máy, hãy bật loa ngoài.")
                }
                return START_STICKY
            }

            ACTION_MANUAL_START -> {
                autoCallMode = false
                manualMode = true
                getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_AUTO_ENABLED, false).apply()
                callWasActive = currentCallState() == TelephonyManager.CALL_STATE_OFFHOOK
                transcriptBuffer = ""
                bestRiskLevel = 0
                lastPartialAnalysisAt = 0L
                lastFinalTranscriptSegment = ""
                lastFinalTranscriptAt = 0L
                speechRecognizedSinceStart = false
                audioInputSilenced = null
                resetCallAiState()
                startAsForeground("Đang nghe thủ công bằng Vosk offline. Hãy bật loa ngoài để nhận lời thoại phía bên kia.")
                startRecognition()
                return START_NOT_STICKY
            }

            ACTION_STOP_ALL -> {
                autoCallMode = false
                manualMode = false
                getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_AUTO_ENABLED, false).apply()
                flushCallAiContext()
                stopRecognition()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_PHONE_STATE -> {
                val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
                if (!state.isNullOrBlank()) handlePhoneState(state)
                return if (autoCallMode) START_STICKY else START_NOT_STICKY
            }

            null -> {
                // START_STICKY có thể khôi phục dịch vụ sau khi tiến trình bị hệ thống thu hồi.
                if (isAutoCallModeEnabled(this)) {
                    autoCallMode = true
                    manualMode = false
                    startAsForeground("Đang chờ cuộc gọi. Micro chưa được mở.")
                    if (currentCallState() == TelephonyManager.CALL_STATE_OFFHOOK) {
                        handlePhoneState(TelephonyManager.EXTRA_STATE_OFFHOOK)
                    }
                    return START_STICKY
                }
                stopSelf()
                return START_NOT_STICKY
            }

            else -> {
                Log.w(TAG, "Ignoring unknown service action")
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    private fun registerPhoneStateReceiver() {
        val filter = IntentFilter(ACTION_PHONE_STATE)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                // PHONE_STATE is emitted by the privileged telephony app, not always the system UID.
                // Require the sender to hold READ_PHONE_STATE while allowing that system broadcast.
                registerReceiver(
                    phoneStateReceiver,
                    filter,
                    Manifest.permission.READ_PHONE_STATE,
                    null,
                    Context.RECEIVER_EXPORTED
                )
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(phoneStateReceiver, filter, Manifest.permission.READ_PHONE_STATE, null)
            }
            receiverRegistered = true
        } catch (error: Exception) {
            Log.e(TAG, "Could not register phone-state receiver", error)
        }
    }

    @Suppress("MissingPermission")
    private fun currentCallState(): Int {
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return TelephonyManager.CALL_STATE_IDLE
        }
        return try {
            getSystemService(TelephonyManager::class.java).callState
        } catch (_: Exception) {
            TelephonyManager.CALL_STATE_IDLE
        }
    }

    private fun handlePhoneState(state: String) {
        val actualState = currentCallState()
        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                if (actualState != TelephonyManager.CALL_STATE_RINGING) return
                if (autoCallMode) {
                    updateForegroundNotification("Có cuộc gọi đến. ScamShield sẽ bắt đầu khi bạn bắt máy.")
                }
            }

            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                if (actualState != TelephonyManager.CALL_STATE_OFFHOOK) return
                val isNewCall = !callWasActive
                callWasActive = true
                if (autoCallMode || manualMode) {
                    if (isNewCall) {
                        transcriptBuffer = ""
                        bestRiskLevel = 0
                        speechRecognizedSinceStart = false
                        audioInputSilenced = null
                        resetCallAiState()
                    }
                    startRecognition()
                }
            }

            TelephonyManager.EXTRA_STATE_IDLE -> {
                if (actualState != TelephonyManager.CALL_STATE_IDLE) return
                if (callWasActive) {
                    callWasActive = false
                    flushCallAiContext()
                    stopRecognition()
                    transcriptBuffer = ""
                    bestRiskLevel = 0
                    if (autoCallMode) {
                        updateForegroundNotification("Cuộc gọi đã kết thúc. ScamShield đang chờ cuộc gọi tiếp theo.")
                    } else {
                        manualMode = false
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun startAsForeground(status: String) {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Theo dõi cuộc gọi", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = buildNotification(status)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateForegroundNotification(status: String) {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(status))
        }
    }

    private fun buildNotification(status: String): Notification {
        val openApp = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_LOW)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("🎙️ ScamShield theo dõi cuộc gọi")
            .setContentText(status)
            .setStyle(Notification.BigTextStyle().bigText(status))
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    /**
     * Load Vosk and start microphone recognition. Model loading happens off the main thread;
     * after the one-time model install, transcription itself is fully offline.
     */
    /**
     * Build our own VOICE_RECOGNITION AudioRecord so Android 10+ can report whether
     * the input is being silenced by another app (for example, an active Messenger call).
     */
    private fun createVoskAudioRecord(): AudioRecord {
        val sampleRate = 16_000
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBufferBytes = AudioRecord.getMinBufferSize(sampleRate, channel, encoding)
        if (minBufferBytes <= 0) {
            throw IllegalStateException("Thiết bị không hỗ trợ đầu vào micro 16 kHz cho Vosk.")
        }

        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .setChannelMask(channel)
            .build()
        val record = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBufferBytes, sampleRate * 2 / 5))
            .build()

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("Không khởi tạo được AudioRecord. Hãy kiểm tra quyền micro.")
        }
        return record
    }

    private fun registerAudioRecordingCallback(
        record: AudioRecord
    ): AudioManager.AudioRecordingCallback? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null

        val callback = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                val ownConfig = configs.firstOrNull {
                    it.clientAudioSessionId == record.audioSessionId
                } ?: return
                onAudioCaptureSilencedChanged(ownConfig.isClientSilenced)
            }
        }
        record.registerAudioRecordingCallback(callback, handler)
        return callback
    }

    private fun onAudioCaptureSilencedChanged(silenced: Boolean) {
        if (audioInputSilenced == silenced) return
        audioInputSilenced = silenced

        if (silenced) {
            val message = "Android đang tạm tắt đầu vào micro của ScamShield vì ứng dụng gọi đang ưu tiên micro. Vosk không nhận được lời nói trong lúc này."
            updateForegroundNotification(message)
            Log.w(TAG, "AudioRecord input is silenced by Android capture policy")
        } else {
            updateForegroundNotification("Micro đã cấp âm thanh cho Vosk. Đang nhận dạng lời nói tiếng Việt trên thiết bị.")
            Log.i(TAG, "AudioRecord input is no longer silenced")
        }
    }

    /**
     * Load Vosk off the main thread. Use an explicit AudioRecord so the service can
     * observe Android's concurrent-capture policy instead of silently analysing zeros.
     */
    private fun startRecognition() {
        if (!VoskModelManager.isInstalled(this)) {
            updateForegroundNotification(
                "Chưa cài mô hình Vosk tiếng Việt. Hãy mở ScamShield và tải mô hình một lần trước khi nghe."
            )
            Store.log(
                this,
                1,
                "Chưa có mô hình nhận dạng tiếng Việt",
                "Cần tải mô hình Vosk một lần; sau khi cài, chuyển giọng nói thành văn bản sẽ chạy offline."
            )
            return
        }

        val generation: Int
        synchronized(recognitionLock) {
            if (running || recognitionStarting) return
            running = true
            recognitionStarting = true
            generation = ++recognitionGeneration
        }
        updateForegroundNotification("Đang nạp mô hình Vosk tiếng Việt offline…")

        Thread({
            var createdModel: Model? = null
            var createdRecognizer: Recognizer? = null
            var createdSpeechService: SpeechService? = null
            var createdAudioRecord: AudioRecord? = null
            var createdAudioCallback: AudioManager.AudioRecordingCallback? = null
            try {
                val loadedModel = Model(VoskModelManager.modelDirectory(this).absolutePath)
                createdModel = loadedModel
                val loadedRecognizer = Recognizer(loadedModel, 16_000.0f)
                createdRecognizer = loadedRecognizer
                val loadedAudioRecord = createVoskAudioRecord()
                createdAudioRecord = loadedAudioRecord
                val loadedSpeechService = SpeechService(loadedRecognizer, 16_000.0f, loadedAudioRecord)
                createdSpeechService = loadedSpeechService
                val loadedAudioCallback = registerAudioRecordingCallback(loadedAudioRecord)
                createdAudioCallback = loadedAudioCallback

                handler.post {
                    val accepted = synchronized(recognitionLock) {
                        if (generation == recognitionGeneration && running) {
                            voskModel = loadedModel
                            voskRecognizer = loadedRecognizer
                            voskSpeechService = loadedSpeechService
                            voskAudioRecord = loadedAudioRecord
                            audioRecordingCallback = loadedAudioCallback
                            audioInputSilenced = null
                            recognitionStarting = false
                            true
                        } else {
                            false
                        }
                    }

                    if (!accepted) {
                        releaseVoskResources(
                            VoskResources(
                                loadedSpeechService,
                                loadedRecognizer,
                                loadedModel,
                                loadedAudioRecord,
                                loadedAudioCallback
                            )
                        )
                        return@post
                    }

                    try {
                        if (!loadedSpeechService.startListening(voskListener)) {
                            throw IllegalStateException("Vosk không thể bắt đầu phiên nhận dạng.")
                        }
                        updateForegroundNotification(
                            "Đang nhận dạng tiếng Việt offline bằng Vosk. Android sẽ báo nếu micro bị ứng dụng gọi khác tắt tiếng."
                        )
                        Log.i(TAG, "Vosk offline recognition started; AudioRecord session=${loadedAudioRecord.audioSessionId}")
                    } catch (error: Exception) {
                        Log.e(TAG, "Could not start Vosk microphone recognition", error)
                        updateForegroundNotification(
                            "Không mở được micro cho Vosk: " +
                                (error.localizedMessage ?: "hãy kiểm tra quyền micro và ứng dụng đang gọi.")
                        )
                        stopRecognition()
                    }
                }
            } catch (error: Exception) {
                Log.e(TAG, "Could not load Vosk Vietnamese model or initialize microphone", error)
                handler.post {
                    synchronized(recognitionLock) {
                        if (generation == recognitionGeneration) {
                            recognitionStarting = false
                            running = false
                        }
                    }
                    releaseVoskResources(
                        VoskResources(
                            createdSpeechService,
                            createdRecognizer,
                            createdModel,
                            createdAudioRecord,
                            createdAudioCallback
                        )
                    )
                    updateForegroundNotification(
                        "Không khởi tạo được Vosk: " +
                            (error.localizedMessage ?: "kiểm tra mô hình và quyền micro.")
                    )
                    Store.log(
                        this,
                        1,
                        "Không khởi tạo được Vosk",
                        (error.localizedMessage ?: "Không rõ nguyên nhân").take(300)
                    )
                }
            }
        }, "ScamShield-VoskStart").apply {
            isDaemon = true
            start()
        }
    }

    private val voskListener = object : RecognitionListener {
        override fun onPartialResult(hypothesis: String) {
            feedVoskHypothesis(hypothesis, "partial", partial = true)
        }

        override fun onResult(hypothesis: String) {
            feedVoskHypothesis(hypothesis, "text", partial = false)
        }

        override fun onFinalResult(hypothesis: String) {
            feedVoskHypothesis(hypothesis, "text", partial = false)
        }

        override fun onError(exception: Exception) {
            if (!running) return
            Log.e(TAG, "Vosk speech recognition error", exception)
            updateForegroundNotification(
                "Vosk không nhận được âm thanh từ micro: " +
                    (exception.localizedMessage ?: "hãy kiểm tra quyền micro và ứng dụng đang gọi.")
            )
            stopRecognition()
        }

        override fun onTimeout() = Unit
    }

    private fun feedVoskHypothesis(payload: String, field: String, partial: Boolean) {
        val recognized = runCatching { JSONObject(payload).optString(field).trim() }
            .getOrDefault("")
            .takeIf { it.isNotBlank() }
            ?: return
        feedRecognizedText(recognized, partial)
    }

    /**
     * Reuse the same conversation-level text analyzer as the message-analysis screen.
     * Partial Vosk hypotheses are throttled; finalized speech segments are accumulated and
     * optionally queued for the separately opted-in AI server.
     */
    private fun feedRecognizedText(recognized: String, partial: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!speechRecognizedSinceStart) {
            speechRecognizedSinceStart = true
            if (audioInputSilenced != true) {
                updateForegroundNotification("Vosk đã nhận được tiếng nói từ micro. ScamShield đang phân tích trên thiết bị.")
            }
        }
        if (partial) {
            if (now - lastPartialAnalysisAt < 900L) return
            lastPartialAnalysisAt = now
        } else {
            if (recognized == lastFinalTranscriptSegment && now - lastFinalTranscriptAt < 1_500L) return
            lastFinalTranscriptSegment = recognized
            lastFinalTranscriptAt = now
        }

        val fullText = (transcriptBuffer + " " + recognized).trim().takeLast(700)
        if (!partial) {
            transcriptBuffer = fullText
            queueCallAiSegment(recognized)
        }

        // This is the exact analyzer used by the "Phân tích tin nhắn" conversation flow.
        val result = ScamDetector.analyzeConversation(fullText)
        if (result.live >= 1 && result.live > bestRiskLevel) {
            bestRiskLevel = result.live
            Alerter.fire(this, result.live)
            val title = if (result.live == 2) {
                "🚨 CẢNH BÁO: cuộc gọi có dấu hiệu LỪA ĐẢO"
            } else {
                "⚠️ Cuộc gọi đáng ngờ"
            }
            Notifier.show(
                this,
                title,
                result.reasons.joinToString(", ") +
                    ". Hãy dừng trao đổi, xác minh qua kênh chính thức và không cung cấp mã xác thực hoặc chuyển tiền.",
                feedbackEventId = AppChatMonitor.newEventId(),
                feedbackCategory = result.reasons.take(3).joinToString("|").ifBlank { "LIVE_CALL_TEXT" },
                feedbackConfidence = if (result.live >= 2) "HIGH" else "MEDIUM",
                learningText = fullText
            )
            Store.log(
                this,
                if (result.live == 2) 2 else 1,
                "Cuộc gọi đang diễn ra",
                result.reasons.joinToString(", ")
            )
        }
    }

    private fun stopRecognition() {
        val resources = synchronized(recognitionLock) {
            recognitionGeneration += 1
            recognitionStarting = false
            running = false
            val old = VoskResources(
                voskSpeechService,
                voskRecognizer,
                voskModel,
                voskAudioRecord,
                audioRecordingCallback
            )
            voskSpeechService = null
            voskRecognizer = null
            voskModel = null
            voskAudioRecord = null
            audioRecordingCallback = null
            audioInputSilenced = null
            speechRecognizedSinceStart = false
            old
        }

        Thread({
            releaseVoskResources(resources)
        }, "ScamShield-VoskStop").apply {
            isDaemon = true
            start()
        }
    }

    private fun releaseVoskResources(resources: VoskResources) {
        val record = resources.audioRecord
        val callback = resources.audioCallback
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && record != null && callback != null) {
            try {
                record.unregisterAudioRecordingCallback(callback)
            } catch (error: Exception) {
                Log.w(TAG, "Could not unregister AudioRecord callback", error)
            }
        }

        try {
            resources.speechService?.cancel()
        } catch (error: Exception) {
            Log.w(TAG, "Could not stop Vosk audio capture cleanly", error)
        }
        try {
            if (resources.speechService != null) {
                resources.speechService.shutdown()
            } else {
                record?.release()
            }
        } catch (error: Exception) {
            Log.w(TAG, "Could not release Vosk AudioRecord", error)
        }
        try {
            resources.recognizer?.close()
        } catch (error: Exception) {
            Log.w(TAG, "Could not close Vosk recognizer", error)
        }
        try {
            resources.model?.close()
        } catch (error: Exception) {
            Log.w(TAG, "Could not close Vosk model", error)
        }
    }

    private fun resetCallAiState() {
        aiUploadTask?.let(handler::removeCallbacks)
        aiUploadTask = null
        aiCallMessages.clear()
        aiSubmittedLatestTimestamp = 0L
        aiUploadDirty = false
        aiBestRiskLevel = 0
        aiLastAlertAt = 0L
        aiLastSegmentFingerprint = ""
        aiMemory = JSONObject()
    }

    private fun queueCallAiSegment(rawText: String) {
        if (!isCloudAiEnabled(this) || Store.str(this, "token").isBlank()) return
        val safeText = redactCallText(rawText)
        if (safeText.isBlank()) return
        val fingerprint = safeText.lowercase().replace(Regex("\\s+"), " ").trim()
        if (fingerprint == aiLastSegmentFingerprint) return
        aiLastSegmentFingerprint = fingerprint
        aiCallMessages += JSONObject()
            .put("sender", "Lời thoại thu qua micro")
            .put("text", safeText.take(480))
            .put("timestamp", System.currentTimeMillis())
        while (aiCallMessages.size > 12) aiCallMessages.removeAt(0)

        aiUploadTask?.let(handler::removeCallbacks)
        val task = Runnable {
            aiUploadTask = null
            sendCallAiContext()
        }
        aiUploadTask = task
        handler.postDelayed(task, 6500L)
    }

    private fun flushCallAiContext() {
        aiUploadTask?.let(handler::removeCallbacks)
        aiUploadTask = null
        sendCallAiContext()
    }

    private fun sendCallAiContext() {
        if (!isCloudAiEnabled(this) || Store.str(this, "token").isBlank() || aiCallMessages.isEmpty()) return
        if (aiRequestInFlight) {
            val latestTimestamp = aiCallMessages.lastOrNull()?.optLong("timestamp") ?: 0L
            if (latestTimestamp > aiSubmittedLatestTimestamp) aiUploadDirty = true
            return
        }
        val messages = JSONArray()
        aiCallMessages.forEach { messages.put(JSONObject(it.toString())) }
        val payload = JSONObject()
            .put("messages", messages)
            .put("memory", JSONObject(aiMemory.toString()))
        aiSubmittedLatestTimestamp = aiCallMessages.lastOrNull()?.optLong("timestamp") ?: 0L
        aiRequestInFlight = true
        Api.call(this, "POST", "/api/monitor/conversation", payload) { code, response ->
            aiRequestInFlight = false
            if (code in 200..299 && response != null &&
                response.has("risk_score") && response.has("summary")
            ) {
                response.optJSONObject("conversation_memory")?.let { aiMemory = JSONObject(it.toString()) }
                val score = response.optInt("risk_score", 0).coerceIn(0, 100)
                val level = when {
                    score >= 70 -> 2
                    score >= 35 -> 1
                    else -> 0
                }
                if (level > aiBestRiskLevel && level > 0) {
                    aiBestRiskLevel = level
                    val now = System.currentTimeMillis()
                    if (now - aiLastAlertAt >= 30_000L) {
                        aiLastAlertAt = now
                        val summary = response.optString("summary").take(500)
                        val evidenceJson = response.optJSONArray("evidence") ?: JSONArray()
                        val evidence = (0 until minOf(evidenceJson.length(), 5))
                            .mapNotNull { evidenceJson.optString(it).takeIf(String::isNotBlank) }
                        val action = response.optString("recommended_action").take(400)
                        val title = if (level == 2) {
                            "🚨 AI ScamShield phát hiện cuộc gọi rủi ro cao"
                        } else {
                            "⚠️ AI ScamShield phát hiện lời thoại đáng ngờ"
                        }
                        val detail = buildString {
                            append(summary.ifBlank { "Nội dung cuộc gọi có dấu hiệu cần xác minh." })
                            if (evidence.isNotEmpty()) append("\nBằng chứng: ").append(evidence.joinToString("; "))
                            if (action.isNotBlank()) append("\nKhuyến nghị: ").append(action)
                            append("\nKhông cung cấp mã xác thực hoặc chuyển tiền khi chưa xác minh.")
                        }.take(900)
                        Alerter.fire(this, level)
                        Notifier.show(
                            this, title, detail,
                            feedbackEventId = AppChatMonitor.newEventId(),
                            feedbackCategory = "CALL_AI_CONTEXT",
                            feedbackConfidence = if (level >= 2) "HIGH" else "MEDIUM",
                            learningText = transcriptBuffer.takeLast(2_000)
                        )
                        Store.log(this, level, title, detail)
                    }
                } else {
                    aiBestRiskLevel = maxOf(aiBestRiskLevel, level)
                }
                updateForegroundNotification(
                    if (level >= 1) "AI server đã phân tích lời thoại; có dấu hiệu cần kiểm tra."
                    else "AI server đã phân tích ngữ cảnh lời thoại gần đây."
                )
            } else {
                val error = response?.optString("error")?.takeIf(String::isNotBlank)
                    ?: "AI server chưa trả kết quả phân tích lời thoại (HTTP $code)."
                Log.w(TAG, error)
                updateForegroundNotification(error.take(110))
            }

            if (aiUploadDirty) {
                aiUploadDirty = false
                handler.postDelayed({ sendCallAiContext() }, 1200L)
            }
        }
    }

    private fun redactCallText(input: String): String {
        var text = input
        text = Regex("(?i)(otp|mã\\s*xác\\s*thực|mã\\s*bảo\\s*mật|verification\\s*code)\\s*[:=\\-]?\\s*\\d{4,8}")
            .replace(text) { match -> match.groupValues[1] + " [đã ẩn]" }
        text = Regex("(?i)(mật\\s*khẩu|password|passcode)\\s*[:=]\\s*[^\\s,;]+")
            .replace(text) { match -> match.groupValues[1] + ": [đã ẩn]" }
        text = text.replace(Regex("(?<!\\d)(?:\\+?84|0)\\d{8,10}(?!\\d)"), "[số điện thoại đã ẩn]")
        text = text.replace(Regex("(?<!\\d)\\d{4,8}(?!\\d)"), "[mã số đã ẩn]")
        text = text.replace(Regex("(?<!\\d)\\d{9,19}(?!\\d)"), "[dãy số đã ẩn]")
        return text.take(480)
    }

    override fun onDestroy() {
        flushCallAiContext()
        stopRecognition()
        if (receiverRegistered) {
            try {
                unregisterReceiver(phoneStateReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
        serviceAlive = false
        super.onDestroy()
    }
}
