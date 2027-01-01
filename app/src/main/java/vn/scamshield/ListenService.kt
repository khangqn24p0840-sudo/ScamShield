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
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import androidx.core.content.ContextCompat

/**
 * Theo dõi cuộc gọi sau khi người dùng chủ động bật chế độ tự động.
 *
 * Dịch vụ microphone được khởi chạy khi Activity còn hiển thị để tuân thủ
 * giới hạn while-in-use trên Android mới. Khi chờ cuộc gọi, dịch vụ không mở
 * mô hình Sherpa và không thu âm. Chỉ khi cuộc gọi chuyển sang OFFHOOK mới nghe.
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
        private const val SHERPA_SAMPLE_RATE = 16_000
        private const val SHERPA_CHUNK_SAMPLES = SHERPA_SAMPLE_RATE * 4
        private const val SHERPA_MIN_FINAL_SAMPLES = SHERPA_SAMPLE_RATE * 3 / 2
        private const val SHERPA_OVERLAP_SAMPLES = SHERPA_SAMPLE_RATE / 2
        private const val SHERPA_QUEUE_CAPACITY = 2
        private const val CALL_ALERT_REPEAT_COOLDOWN_MS = 12_000L
        // Use up to four available CPU cores. The Tab A has a quad-core CPU; the
        // runtime cap keeps this bounded on other devices.
        private val SHERPA_THREAD_COUNT = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        // Lightweight speech-activity gate. A little background noise must not be sent
        // to offline ASR, which can hallucinate words from non-speech audio.
        private const val SHERPA_VAD_FRAME_SAMPLES = SHERPA_SAMPLE_RATE / 50 // 20 ms
        private const val SHERPA_VAD_FRAME_RMS_THRESHOLD = 320.0
        private const val SHERPA_VAD_FRAME_PEAK_THRESHOLD = 900
        private const val SHERPA_VAD_MIN_ACTIVE_FRAMES = 10
        private const val SHERPA_VAD_MIN_CONSECUTIVE_FRAMES = 3
        private const val CALL_SHORT_TRANSCRIPT_REPEAT_MS = 15_000L
        private val CALL_FILLER_WORDS = setOf(
            "u", "um", "uh", "o", "a", "e", "da", "vang", "alo", "day", "roi", "nhe", "nha"
        )
        private val CALL_EXPLICIT_CREDENTIAL_REQUEST = Regex(
            """(?:gui|doc|cung cap|nhap|noi lai|doc lai|chuyen).{0,45}(?:otp|o\\s*t\\s*p|ma xac thuc|ma xac minh|ma bao mat|mat khau)|(?:otp|o\\s*t\\s*p|ma xac thuc|ma xac minh|ma bao mat|mat khau).{0,45}(?:gui|doc|cung cap|nhap|noi lai|doc lai|chuyen)"""
        )

        private const val ACTION_MANUAL_START = "vn.scamshield.action.MANUAL_LISTEN_START"
        private const val ACTION_AUTO_ARM = "vn.scamshield.action.AUTO_LISTEN_ARM"
        private const val ACTION_STOP_ALL = "vn.scamshield.action.LISTEN_STOP_ALL"
        private const val ACTION_PHONE_STATE = "android.intent.action.PHONE_STATE"

        @Volatile var running = false
            private set
        @Volatile var recognitionLoading = false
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
    private var sherpaRecognizer: OfflineRecognizer? = null
    private var sherpaAudioRecord: AudioRecord? = null
    private var audioRecordingCallback: AudioManager.AudioRecordingCallback? = null
    private var sherpaCaptureThread: Thread? = null
    private var sherpaWorkerThread: Thread? = null
    private var sherpaQueue: ArrayBlockingQueue<ShortArray>? = null
    @Volatile private var audioInputSilenced: Boolean? = null
    @Volatile private var speechRecognizedSinceStart = false

    private var recognitionGeneration = 0
    private var recognitionStarting = false
    private var lastFinalTranscriptSegment = ""
    private var lastFinalTranscriptAt = 0L
    private var autoCallMode = false
    private var manualMode = false
    private var callWasActive = false
    private var receiverRegistered = false
    private var transcriptBuffer = ""
    private var bestRiskLevel = 0
    private var lastAlertReasonFingerprint = ""
    private var lastAlertAt = 0L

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
                lastAlertReasonFingerprint = ""
                lastAlertAt = 0L
                lastFinalTranscriptSegment = ""
                lastFinalTranscriptAt = 0L
                speechRecognizedSinceStart = false
                audioInputSilenced = null
                resetCallAiState()
                startAsForeground("Đang nghe thủ công bằng Sherpa offline. Hãy bật loa ngoài để nhận lời thoại phía bên kia.")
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
                        lastAlertReasonFingerprint = ""
                        lastAlertAt = 0L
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
     * Build a 16 kHz mono microphone recorder. Android may silence this input while
     * another calling app owns the microphone; the recording callback reports that state.
     */
    private fun createSherpaAudioRecord(): AudioRecord {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBufferBytes = AudioRecord.getMinBufferSize(SHERPA_SAMPLE_RATE, channel, encoding)
        if (minBufferBytes <= 0) {
            throw IllegalStateException("Thiết bị không hỗ trợ đầu vào micro 16 kHz cho Sherpa.")
        }

        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(SHERPA_SAMPLE_RATE)
            .setChannelMask(channel)
            .build()
        val record = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBufferBytes, SHERPA_SAMPLE_RATE * 2 / 2))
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
        val callbackExecutor = Executor { command -> handler.post(command) }
        record.registerAudioRecordingCallback(callbackExecutor, callback)
        return callback
    }

    private fun onAudioCaptureSilencedChanged(silenced: Boolean) {
        if (audioInputSilenced == silenced) return
        audioInputSilenced = silenced

        if (silenced) {
            val message = "Android đang tạm tắt đầu vào micro của ScamShield vì ứng dụng gọi đang ưu tiên micro. Sherpa-ONNX không nhận được âm thanh trong lúc này."
            updateForegroundNotification(message)
            Log.w(TAG, "AudioRecord input is silenced by Android capture policy")
        } else {
            updateForegroundNotification("Micro đã cấp âm thanh cho Sherpa. Đang thu đoạn âm thanh để nhận dạng tiếng Việt offline.")
            Log.i(TAG, "AudioRecord input is no longer silenced")
        }
    }

    /**
     * Load the offline Sherpa-ONNX recognizer once. Microphone capture stays on its own
     * thread; Float PCM is decoded from short overlapping windows and sent into the
     * shared ScamDetector pipeline.
     */
    private fun startRecognition() {
        if (!SherpaModelManager.isSupportedDevice()) {
            updateForegroundNotification("Bản Sherpa-ONNX này yêu cầu thiết bị arm64-v8a. Chưa thể bắt đầu nghe.")
            return
        }
        if (!SherpaModelManager.isInstalled(this)) {
            updateForegroundNotification("Chưa cài mô hình Zipformer tiếng Việt. Hãy tải mô hình một lần trước khi nghe.")
            Store.log(this, 1, "Chưa có mô hình nhận dạng Sherpa-ONNX",
                "Cần tải Zipformer tiếng Việt INT8 một lần; sau khi cài, nhận dạng chạy offline.")
            return
        }

        val generation: Int
        synchronized(recognitionLock) {
            if (running || recognitionStarting) return
            running = true
            recognitionLoading = true
            recognitionStarting = true
            generation = ++recognitionGeneration
        }
        updateForegroundNotification("Đang nạp Sherpa-ONNX Zipformer tiếng Việt INT8…")

        Thread({
            var createdRecognizer: OfflineRecognizer? = null
            var createdAudioRecord: AudioRecord? = null
            var createdAudioCallback: AudioManager.AudioRecordingCallback? = null
            try {
                val loadedRecognizer = OfflineRecognizer(
                    config = OfflineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = SHERPA_SAMPLE_RATE, featureDim = 80),
                        modelConfig = OfflineModelConfig(
                            transducer = OfflineTransducerModelConfig(
                                encoder = SherpaModelManager.encoderFile(this@ListenService).absolutePath,
                                decoder = SherpaModelManager.decoderFile(this@ListenService).absolutePath,
                                joiner = SherpaModelManager.joinerFile(this@ListenService).absolutePath
                            ),
                            tokens = SherpaModelManager.tokensFile(this@ListenService).absolutePath,
                            numThreads = SHERPA_THREAD_COUNT,
                            provider = "cpu"
                        )
                    )
                )
                createdRecognizer = loadedRecognizer
                val loadedAudioRecord = createSherpaAudioRecord()
                createdAudioRecord = loadedAudioRecord
                val loadedAudioCallback = registerAudioRecordingCallback(loadedAudioRecord)
                createdAudioCallback = loadedAudioCallback
                val queue = ArrayBlockingQueue<ShortArray>(SHERPA_QUEUE_CAPACITY)

                val workerThread = Thread({
                    transcribeSherpaQueue(generation, loadedRecognizer, queue)
                }, "ScamShield-SherpaInfer")
                val captureThread = Thread({
                    captureSherpaAudio(generation, loadedAudioRecord, loadedAudioCallback, queue)
                }, "ScamShield-SherpaAudio")

                val accepted = synchronized(recognitionLock) {
                    if (generation == recognitionGeneration && running) {
                        sherpaRecognizer = loadedRecognizer
                        sherpaAudioRecord = loadedAudioRecord
                        audioRecordingCallback = loadedAudioCallback
                        sherpaCaptureThread = captureThread
                        sherpaWorkerThread = workerThread
                        sherpaQueue = queue
                        audioInputSilenced = null
                        speechRecognizedSinceStart = false
                        recognitionStarting = false
                        recognitionLoading = false
                        true
                    } else false
                }

                if (!accepted) {
                    releaseSherpaLoadResources(loadedRecognizer, loadedAudioRecord, loadedAudioCallback)
                    return@Thread
                }

                Log.i(TAG, "Sherpa-ONNX performance config: threads=" + SHERPA_THREAD_COUNT +
                    ", chunkSeconds=" + (SHERPA_CHUNK_SAMPLES / SHERPA_SAMPLE_RATE) +
                    ", overlapMs=500, model=Zipformer-VI-INT8-2025-04-20, decode=offline-greedy")
                updateForegroundNotification("Sherpa-ONNX đang nghe micro. Nhận dạng tiếng Việt theo từng đoạn 4 giây.")
                workerThread.start()
                captureThread.start()
            } catch (error: Throwable) {
                synchronized(recognitionLock) {
                    if (generation == recognitionGeneration) {
                        recognitionStarting = false
                        recognitionLoading = false
                        running = false
                        sherpaRecognizer = null
                        sherpaAudioRecord = null
                        audioRecordingCallback = null
                        sherpaCaptureThread = null
                        sherpaWorkerThread = null
                        sherpaQueue = null
                    }
                }
                releaseSherpaLoadResources(createdRecognizer, createdAudioRecord, createdAudioCallback)
                Log.e(TAG, "Could not load Sherpa-ONNX or initialize microphone", error)
                val message = error.localizedMessage ?: error.javaClass.simpleName
                updateForegroundNotification("Không khởi tạo được Sherpa-ONNX: " + message.take(100))
                Store.log(this, 1, "Không khởi tạo được Sherpa-ONNX", message.take(300))
            }
        }, "ScamShield-SherpaStart").apply {
            isDaemon = true
            start()
        }
    }

    private fun isCurrentCapture(generation: Int, record: AudioRecord): Boolean =
        synchronized(recognitionLock) {
            generation == recognitionGeneration &&
                running &&
                sherpaAudioRecord === record
        }

    private fun captureSherpaAudio(
        generation: Int,
        record: AudioRecord,
        callback: AudioManager.AudioRecordingCallback?,
        queue: ArrayBlockingQueue<ShortArray>
    ) {
        var samplesInChunk = 0
        var chunk = ShortArray(SHERPA_CHUNK_SAMPLES)
        var pendingChunk: ShortArray? = null
        var overloaded = false
        var captureFailure: String? = null

        try {
            if (!isCurrentCapture(generation, record)) return
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IOException("Android không cho phép bắt đầu thu âm bằng micro.")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { record.activeRecordingConfiguration }
                    .getOrNull()
                    ?.let { onAudioCaptureSilencedChanged(it.isClientSilenced) }
            }
            if (audioInputSilenced != true) {
                updateForegroundNotification(
                    "Đang thu âm cho Sherpa. Mỗi đoạn khoảng 4 giây sẽ được nhận dạng offline."
                )
            }
            Log.i(TAG, "Sherpa AudioRecord started; session=${record.audioSessionId}")

            while (isCurrentCapture(generation, record) && !Thread.currentThread().isInterrupted) {
                val samples = record.read(chunk, samplesInChunk, chunk.size - samplesInChunk)
                if (samples > 0) {
                    samplesInChunk += samples
                    if (samplesInChunk == chunk.size) {
                        val completedChunk = chunk
                        if (VoiceAlerter.isSpeakingOrCoolingDown()) {
                            Log.i(TAG, "Skipped Sherpa chunk while ScamShield TTS was speaking/cooling down")
                        } else if (!hasSpeechLikeEnergy(completedChunk)) {
                            Log.i(TAG, "Skipped non-speech/low-energy Sherpa chunk (${completedChunk.size} samples)")
                        } else if (!queue.offer(completedChunk)) {
                            pendingChunk = completedChunk
                            samplesInChunk = 0
                            overloaded = true
                            Log.w(TAG, "Sherpa inference queue is full; stopping capture to avoid unbounded lag")
                            updateForegroundNotification(
                                "Sherpa-ONNX đang xử lý chậm hơn tốc độ thu âm. ScamShield tạm dừng micro và hoàn tất các đoạn đã thu."
                            )
                            break
                        }
                        // Keep a 0.5-second overlap from the previous chunk so words at
                        // boundaries remain understandable. The transcript merger removes duplicates.
                        chunk = ShortArray(SHERPA_CHUNK_SAMPLES)
                        System.arraycopy(
                            completedChunk,
                            completedChunk.size - SHERPA_OVERLAP_SAMPLES,
                            chunk,
                            0,
                            SHERPA_OVERLAP_SAMPLES
                        )
                        samplesInChunk = SHERPA_OVERLAP_SAMPLES
                        Log.i(TAG, "Sherpa captured a 4-second audio chunk with 0.5s overlap; queued=" + queue.size)
                    }
                } else if (samples < 0) {
                    if (isCurrentCapture(generation, record)) {
                        throw IOException("AudioRecord trả lỗi khi đọc micro: $samples")
                    }
                    break
                }
            }
        } catch (error: Throwable) {
            if (isCurrentCapture(generation, record)) {
                captureFailure = error.localizedMessage ?: error.javaClass.simpleName
                Log.e(TAG, "Sherpa microphone capture failed", error)
                Store.log(
                    this,
                    1,
                    "Lỗi thu âm cuộc gọi",
                    captureFailure.take(300)
                )
            }
        } finally {
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                runCatching { record.stop() }
            }

            // Preserve a complete chunk that could not be queued, then transcribe any
            // useful final tail (at least 1.5 seconds) before the worker receives EOS.
            pendingChunk?.let { pending ->
                if (VoiceAlerter.isSpeakingOrCoolingDown()) {
                    Log.i(TAG, "Skipped pending Sherpa chunk captured during ScamShield TTS")
                } else if (!hasSpeechLikeEnergy(pending)) {
                    Log.i(TAG, "Skipped non-speech/low-energy pending Sherpa chunk (${pending.size} samples)")
                } else {
                    enqueueSherpaChunk(queue, pending)
                }
            }
            if (samplesInChunk >= SHERPA_MIN_FINAL_SAMPLES) {
                val finalChunk = chunk.copyOf(samplesInChunk)
                if (VoiceAlerter.isSpeakingOrCoolingDown()) {
                    Log.i(TAG, "Skipped final Sherpa chunk captured during ScamShield TTS")
                } else if (!hasSpeechLikeEnergy(finalChunk)) {
                    Log.i(TAG, "Skipped non-speech/low-energy final Sherpa chunk (${finalChunk.size} samples)")
                } else {
                    enqueueSherpaChunk(queue, finalChunk)
                    Log.i(TAG, "Sherpa queued final partial chunk (${samplesInChunk} samples)")
                }
            }
            enqueueSherpaChunk(queue, ShortArray(0))

            releaseSherpaAudioRecord(record, callback)
            val wasCurrent = synchronized(recognitionLock) {
                if (sherpaAudioRecord === record && generation == recognitionGeneration) {
                    sherpaAudioRecord = null
                    audioRecordingCallback = null
                    sherpaCaptureThread = null
                    running = false
                    audioInputSilenced = null
                    speechRecognizedSinceStart = false
                    true
                } else {
                    false
                }
            }
            if (wasCurrent) {
                val status = when {
                    overloaded -> "Đã tạm dừng thu âm vì Sherpa xử lý chậm. Đang hoàn tất phần âm thanh đã thu."
                    captureFailure != null -> "Thu âm đã dừng: " + captureFailure.take(80) + ". Sherpa-ONNX đang hoàn tất."
                    else -> "Đã dừng thu âm. Sherpa-ONNX đang xử lý nốt các đoạn đã ghi."
                }
                updateForegroundNotification(status)
            }
        }
    }

    /**
     * A small energy-based VAD pre-filter for 16 kHz PCM.
     *
     * We inspect 20 ms frames and require several frames with speech-like energy
     * and zero-crossing activity. This prevents silence, steady hum and quiet
     * background noise from being fed to Sherpa, where ASR may invent a transcript.
     * It is deliberately independent of ScamDetector and does not alter its rules.
     */
    private fun hasSpeechLikeEnergy(samples: ShortArray): Boolean {
        if (samples.size < SHERPA_VAD_FRAME_SAMPLES * SHERPA_VAD_MIN_ACTIVE_FRAMES) return false

        var activeFrames = 0
        var consecutiveActiveFrames = 0
        var longestActiveRun = 0
        var frameStart = 0

        while (frameStart + SHERPA_VAD_FRAME_SAMPLES <= samples.size) {
            var sumSquares = 0.0
            var peak = 0
            var zeroCrossings = 0
            var previous = samples[frameStart].toInt()

            for (offset in 0 until SHERPA_VAD_FRAME_SAMPLES) {
                val value = samples[frameStart + offset].toInt()
                val amplitude = kotlin.math.abs(value)
                sumSquares += value.toDouble() * value.toDouble()
                if (amplitude > peak) peak = amplitude
                if ((value >= 0 && previous < 0) || (value < 0 && previous >= 0)) {
                    zeroCrossings++
                }
                previous = value
            }

            val rms = kotlin.math.sqrt(sumSquares / SHERPA_VAD_FRAME_SAMPLES)
            val speechLikeFrame = rms >= SHERPA_VAD_FRAME_RMS_THRESHOLD &&
                peak >= SHERPA_VAD_FRAME_PEAK_THRESHOLD &&
                zeroCrossings in 3..120

            if (speechLikeFrame) {
                activeFrames++
                consecutiveActiveFrames++
                if (consecutiveActiveFrames > longestActiveRun) {
                    longestActiveRun = consecutiveActiveFrames
                }
            } else {
                consecutiveActiveFrames = 0
            }
            frameStart += SHERPA_VAD_FRAME_SAMPLES
        }

        return activeFrames >= SHERPA_VAD_MIN_ACTIVE_FRAMES &&
            longestActiveRun >= SHERPA_VAD_MIN_CONSECUTIVE_FRAMES
    }

    private fun enqueueSherpaChunk(queue: ArrayBlockingQueue<ShortArray>, chunk: ShortArray) {
        var interrupted = false
        while (true) {
            try {
                queue.put(chunk)
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun transcribeSherpaQueue(
        generation: Int,
        recognizer: OfflineRecognizer,
        queue: ArrayBlockingQueue<ShortArray>
    ) {
        var chunkIndex = 0
        var processedChunks = 0
        var lastFailure: String? = null
        try {
            while (true) {
                val samples = queue.take()
                if (samples.isEmpty()) break
                chunkIndex += 1
                if (VoiceAlerter.isSpeakingOrCoolingDown()) {
                    Log.i(TAG, "Skipped queued Sherpa chunk while ScamShield TTS was speaking/cooling down")
                    continue
                }
                val audioDurationMs = maxOf(1L, samples.size.toLong() * 1_000L / SHERPA_SAMPLE_RATE)
                val stream = recognizer.createStream()
                try {
                    val floatSamples = FloatArray(samples.size) { index -> samples[index].toFloat() / 32768.0f }
                    stream.acceptWaveform(floatSamples, sampleRate = SHERPA_SAMPLE_RATE)
                    val inferenceStarted = SystemClock.elapsedRealtimeNanos()
                    recognizer.decode(stream)
                    val inferenceMs = (SystemClock.elapsedRealtimeNanos() - inferenceStarted) / 1_000_000L
                    val result = recognizer.getResult(stream)
                    processedChunks += 1
                    val rtfTenths = inferenceMs * 10L / audioDurationMs
                    val rtfLabel = "${rtfTenths / 10L}.${rtfTenths % 10L}x"
                    Log.i(TAG, "Sherpa-ONNX chunk #" + chunkIndex + ": inference=" + inferenceMs +
                        "ms, audio=" + audioDurationMs + "ms, RTF=" + rtfLabel +
                        ", threads=" + SHERPA_THREAD_COUNT + ", " + result.text.length +
                        " chars, transcript=" + diagnosticTranscriptPreview(result.text))
                    if (result.text.isNotBlank()) feedRecognizedText(result.text)
                } finally {
                    runCatching { stream.release() }
                        .onFailure { Log.w(TAG, "Could not release Sherpa-ONNX stream", it) }
                }
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "Sherpa-ONNX inference worker interrupted", error)
        } catch (error: Throwable) {
            Log.e(TAG, "Sherpa-ONNX inference worker failed", error)
            lastFailure = error.localizedMessage ?: error.javaClass.simpleName
        } finally {
            runCatching { recognizer.release() }
                .onFailure { Log.e(TAG, "Could not release Sherpa-ONNX recognizer", it) }
            synchronized(recognitionLock) {
                if (sherpaRecognizer === recognizer) sherpaRecognizer = null
                if (sherpaWorkerThread === Thread.currentThread()) sherpaWorkerThread = null
                if (sherpaQueue === queue) sherpaQueue = null
            }
            if (serviceAlive) {
                val status = when {
                    lastFailure != null -> "Sherpa-ONNX đã dừng sau lỗi: " + lastFailure.take(90)
                    processedChunks > 0 -> "Sherpa-ONNX đã nhận dạng xong " + processedChunks + " đoạn âm thanh."
                    else -> "Sherpa-ONNX đã dừng. Chưa có đoạn âm thanh đủ dài để nhận dạng."
                }
                updateForegroundNotification(status)
            }
        }
    }

    private fun releaseSherpaAudioRecord(
        record: AudioRecord?,
        callback: AudioManager.AudioRecordingCallback?
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && record != null && callback != null) {
            runCatching { record.unregisterAudioRecordingCallback(callback) }
                .onFailure { Log.w(TAG, "Could not unregister AudioRecord callback", it) }
        }
        runCatching { record?.release() }
            .onFailure { Log.w(TAG, "Could not release Sherpa AudioRecord", it) }
    }

    private fun releaseSherpaLoadResources(
        recognizer: OfflineRecognizer?,
        record: AudioRecord?,
        callback: AudioManager.AudioRecordingCallback?
    ) {
        releaseSherpaAudioRecord(record, callback)
        recognizer?.let {
            runCatching { it.release() }
                .onFailure { error -> Log.w(TAG, "Could not release unused Sherpa-ONNX recognizer", error) }
        }
    }

    /**
     * Merge exact word overlap between adjacent Sherpa chunks so boundary audio can be
     * transcribed twice without duplicating the same words in the conversation context.
     */
    private fun mergeSherpaTranscript(previous: String, next: String): String {
        val previousWords = previous.trim().split(Regex("\\s+")).filter(String::isNotBlank)
        val nextWords = next.trim().split(Regex("\\s+")).filter(String::isNotBlank)
        if (previousWords.isEmpty()) return nextWords.joinToString(" ")
        if (nextWords.isEmpty()) return previousWords.joinToString(" ")

        fun normalizeWord(word: String): String =
            ScamDetector.norm(word).replace(Regex("[^a-z0-9]+"), "")

        val maxOverlap = minOf(10, previousWords.size, nextWords.size)
        var overlap = 0
        for (candidate in maxOverlap downTo 2) {
            val suffix = previousWords.takeLast(candidate).map(::normalizeWord)
            val prefix = nextWords.take(candidate).map(::normalizeWord)
            if (suffix == prefix && suffix.all { it.isNotBlank() }) {
                overlap = candidate
                break
            }
        }
        return (previousWords + nextWords.drop(overlap)).joinToString(" ")
    }

    /**
     * Reuse the same conversation-level analyzer as typed messages and chat monitoring.
     * Sherpa produces a finalized transcript per chunk; the shared analyzer still owns
     * the single score and the single final verdict.
     */
    private fun feedRecognizedText(recognized: String) {
        val text = recognized.trim()
        if (text.isBlank()) return
        val now = SystemClock.elapsedRealtime()
        val normalizedSegment = ScamDetector.norm(text)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val shortSegment = normalizedSegment.split(" ").filter(String::isNotBlank).size <= 2
        val previousNormalizedSegment = ScamDetector.norm(lastFinalTranscriptSegment)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (shortSegment && normalizedSegment == previousNormalizedSegment &&
            now - lastFinalTranscriptAt < CALL_SHORT_TRANSCRIPT_REPEAT_MS
        ) {
            Log.i(TAG, "Skipped repeated short call transcript: ${diagnosticTranscriptPreview(text)}")
            return
        }
        if (!speechRecognizedSinceStart) {
            speechRecognizedSinceStart = true
            if (audioInputSilenced != true) {
                updateForegroundNotification("Sherpa-ONNX đã nhận dạng lời nói. ScamShield đang phân tích trên thiết bị.")
            }
        }
        if (text == lastFinalTranscriptSegment && now - lastFinalTranscriptAt < 1_500L) return
        lastFinalTranscriptSegment = text
        lastFinalTranscriptAt = now

        // Keep the same 2,000-character context window as the on-device Logistic model.
        val fullText = mergeSherpaTranscript(transcriptBuffer, text).takeLast(2_000)
        transcriptBuffer = fullText

        if (isLowInformationCallTranscript(fullText)) {
            Log.i(TAG, "Buffered short/low-information call transcript; waiting for more speech context")
            updateForegroundNotification("Đã nghe âm thanh nhưng chưa đủ lời thoại rõ ràng để phân tích.")
            return
        }
        queueCallAiSegment(text)

        val result = try {
            ScamDetector.analyzeConversation(fullText)
        } catch (error: Throwable) {
            Log.e(TAG, "On-device analysis failed for a Sherpa-ONNX transcript", error)
            updateForegroundNotification("Sherpa-ONNX đã nhận dạng lời nói nhưng ScamShield gặp lỗi khi phân tích.")
            return
        }

        Log.i(
            TAG,
            "Sherpa-ONNX final transcript (${text.length} chars): ${diagnosticTranscriptPreview(text)}"
        )
        Log.i(
            TAG,
            "On-device call analysis: score=${result.score}, live=${result.live}, " +
                "previousBest=$bestRiskLevel, reasons=${result.reasons.joinToString(" | ").take(500)}"
        )

        val modelOnly = result.reasons.isNotEmpty() && result.reasons.all {
            it.startsWith("Mô hình logistic Kotlin:") ||
                it.startsWith("Phản hồi cá nhân ") ||
                it.startsWith("Không áp dụng giảm điểm cá nhân")
        }
        val meaningfulWordCount = meaningfulCallWordCount(fullText)
        // A short/noisy ASR fragment must not create a live warning from ML probability alone.
        // Explicit Rule Engine/context evidence remains eligible for the existing early warning.
        val modelOnlyHasEnoughEvidence = result.score >= 30 && meaningfulWordCount >= 4
        val alertLive = if (modelOnly && !modelOnlyHasEnoughEvidence) 0 else result.live

        val semanticRiskFingerprint = result.reasons
            .filterNot {
                it.startsWith("Mô hình logistic Kotlin:") ||
                    it.startsWith("Phản hồi cá nhân ") ||
                    it.startsWith("Không áp dụng giảm điểm cá nhân")
            }
            .sorted()
            .joinToString("|")
        val riskEscalated = alertLive > bestRiskLevel
        val newSemanticEvidence = semanticRiskFingerprint.isNotBlank() &&
            semanticRiskFingerprint != lastAlertReasonFingerprint
        val cooldownComplete = lastAlertAt == 0L ||
            now - lastAlertAt >= CALL_ALERT_REPEAT_COOLDOWN_MS
        val shouldAlert = alertLive >= 1 &&
            (riskEscalated || (newSemanticEvidence && cooldownComplete))
        bestRiskLevel = maxOf(bestRiskLevel, alertLive)

        Log.i(
            TAG,
            "Unified call verdict: contextChars=${fullText.length}, meaningfulWords=$meaningfulWordCount, " +
                "modelOnly=$modelOnly, alertLive=$alertLive, newEvidence=$newSemanticEvidence, " +
                "riskEscalated=$riskEscalated, alert=$shouldAlert"
        )

        if (shouldAlert) {
            lastAlertReasonFingerprint = semanticRiskFingerprint
            lastAlertAt = now
            val title = if (alertLive == 2) {
                "🚨 CẢNH BÁO: cuộc gọi có dấu hiệu LỪA ĐẢO"
            } else {
                "⚠️ Cuộc gọi đáng ngờ"
            }
            runCatching { Alerter.fire(this, alertLive) }
                .onFailure { Log.e(TAG, "Could not show call overlay/vibration alert", it) }
            val notificationShown = runCatching {
                Notifier.show(
                    this,
                    title,
                    result.reasons.joinToString(", ") +
                        ". Hãy dừng trao đổi, xác minh qua kênh chính thức và không cung cấp mã xác thực hoặc chuyển tiền.",
                    feedbackEventId = AppChatMonitor.newEventId(),
                    feedbackCategory = result.reasons.take(3).joinToString("|").ifBlank { "LIVE_CALL_TEXT" },
                    feedbackConfidence = if (result.live >= 2) "HIGH" else "MEDIUM",
                    learningText = fullText,
                    alertLevel = alertLive
                )
            }.onFailure { Log.e(TAG, "Could not post call-risk notification", it) }
                .getOrDefault(false)

            Store.log(
                this,
                if (alertLive == 2) 2 else 1,
                "Cuộc gọi đang diễn ra",
                result.reasons.joinToString(", ")
            )
            updateForegroundNotification(
                if (notificationShown) {
                    "Sherpa-ONNX phát cảnh báo cuộc gọi: ${result.score}/100. ${if (result.live == 2) "Nguy cơ cao." else "Cần xác minh."}"
                } else {
                    "Đã phát hiện dấu hiệu đáng ngờ (${result.score}/100); cảnh báo có thể đã được gộp do trùng lặp."
                }
            )
        } else {
            updateForegroundNotification(
                if (modelOnly && alertLive == 0) {
                    "Tín hiệu ML đơn lẻ chưa đủ ngữ cảnh để cảnh báo. ScamShield tiếp tục nghe."
                } else {
                    "Sherpa-ONNX đã phân tích lời nói: ${result.score}/100. Chưa đủ ngưỡng cảnh báo."
                }
            )
        }
    }

    private fun meaningfulCallWordCount(text: String): Int {
        val normalized = ScamDetector.norm(text)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isBlank()) return 0
        return normalized.split(" ")
            .filter { it.isNotBlank() && it !in CALL_FILLER_WORDS }
            .size
    }

    private fun isLowInformationCallTranscript(text: String): Boolean {
        val normalized = ScamDetector.norm(text)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isBlank()) return true
        if (CALL_EXPLICIT_CREDENTIAL_REQUEST.containsMatchIn(normalized)) return false
        return meaningfulCallWordCount(text) < 3 || normalized.length < 12
    }

    private fun diagnosticTranscriptPreview(text: String): String =
        text
            .replace(Regex("""https?://\S+|www\.\S+""", RegexOption.IGNORE_CASE), "[link]")
            .replace(Regex("""[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}""", RegexOption.IGNORE_CASE), "[email]")
            .replace(Regex("""(?<!\d)\d{4,}(?!\d)"""), "[dãy số]")
            .replace(Regex("\\s+"), " ")
            .take(180)

    private fun stopRecognition() {
        val record = synchronized(recognitionLock) {
            recognitionGeneration += 1
            recognitionStarting = false
            recognitionLoading = false
            running = false
            val oldRecord = sherpaAudioRecord
            sherpaRecognizer = null
            sherpaAudioRecord = null
            audioRecordingCallback = null
            sherpaCaptureThread = null
            sherpaWorkerThread = null
            sherpaQueue = null
            audioInputSilenced = null
            speechRecognizedSinceStart = false
            oldRecord
        }

        // Stop the recorder to unblock AudioRecord.read(). The capture thread queues EOS;
        // the inference worker drains already-recorded chunks and releases the native model.
        if (record?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
            runCatching { record.stop() }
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
