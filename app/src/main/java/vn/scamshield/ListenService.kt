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
import dev.ffmpegkit.whisper.Whisper
import dev.ffmpegkit.whisper.WhisperConfig
import dev.ffmpegkit.whisper.WhisperModel
import kotlinx.coroutines.runBlocking
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import androidx.core.content.ContextCompat

/**
 * Theo dõi cuộc gọi sau khi người dùng chủ động bật chế độ tự động.
 *
 * Dịch vụ microphone được khởi chạy khi Activity còn hiển thị để tuân thủ
 * giới hạn while-in-use trên Android mới. Khi chờ cuộc gọi, dịch vụ không mở
 * mô hình Whisper và không thu âm. Chỉ khi cuộc gọi chuyển sang OFFHOOK mới nghe.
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
        private const val WHISPER_SAMPLE_RATE = 16_000
        private const val WHISPER_CHUNK_SAMPLES = WHISPER_SAMPLE_RATE * 8
        private const val WHISPER_MIN_FINAL_SAMPLES = WHISPER_SAMPLE_RATE * 3 / 2
        private const val WHISPER_OVERLAP_SAMPLES = WHISPER_SAMPLE_RATE
        private const val WHISPER_QUEUE_CAPACITY = 2
        // Use up to four available CPU cores. The Tab A has a quad-core CPU; the
        // runtime cap keeps this bounded on other devices.
        private val WHISPER_THREAD_COUNT = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        // Deliberately conservative: skip only chunks that are almost digitally silent.
        private const val WHISPER_SILENCE_MEAN_ABS_THRESHOLD = 90L
        private const val WHISPER_SILENCE_PEAK_THRESHOLD = 600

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
    private var whisperModel: WhisperModel? = null
    private var whisperAudioRecord: AudioRecord? = null
    private var audioRecordingCallback: AudioManager.AudioRecordingCallback? = null
    private var whisperCaptureThread: Thread? = null
    private var whisperWorkerThread: Thread? = null
    private var whisperQueue: ArrayBlockingQueue<ShortArray>? = null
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
                lastFinalTranscriptSegment = ""
                lastFinalTranscriptAt = 0L
                speechRecognizedSinceStart = false
                audioInputSilenced = null
                resetCallAiState()
                startAsForeground("Đang nghe thủ công bằng Whisper offline. Hãy bật loa ngoài để nhận lời thoại phía bên kia.")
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
     * Build a 16 kHz mono microphone recorder. Android may silence this input while
     * another calling app owns the microphone; the recording callback reports that state.
     */
    private fun createWhisperAudioRecord(): AudioRecord {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBufferBytes = AudioRecord.getMinBufferSize(WHISPER_SAMPLE_RATE, channel, encoding)
        if (minBufferBytes <= 0) {
            throw IllegalStateException("Thiết bị không hỗ trợ đầu vào micro 16 kHz cho Whisper.")
        }

        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(WHISPER_SAMPLE_RATE)
            .setChannelMask(channel)
            .build()
        val record = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBufferBytes, WHISPER_SAMPLE_RATE * 2 / 2))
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
            val message = "Android đang tạm tắt đầu vào micro của ScamShield vì ứng dụng gọi đang ưu tiên micro. Whisper không nhận được âm thanh trong lúc này."
            updateForegroundNotification(message)
            Log.w(TAG, "AudioRecord input is silenced by Android capture policy")
        } else {
            updateForegroundNotification("Micro đã cấp âm thanh cho Whisper. Đang thu đoạn âm thanh để nhận dạng tiếng Việt offline.")
            Log.i(TAG, "AudioRecord input is no longer silenced")
        }
    }

    /**
     * Load Whisper once, then keep microphone capture and native inference on separate
     * threads. The free Android AAR exposes file-based transcription, so audio is grouped
     * into 8-second PCM/WAV chunks before it enters the shared ScamDetector pipeline.
     */
    private fun startRecognition() {
        if (!WhisperModelManager.isSupportedDevice()) {
            updateForegroundNotification("Bản Whisper thử nghiệm yêu cầu thiết bị arm64-v8a. Chưa thể bắt đầu nghe.")
            return
        }
        if (!WhisperModelManager.isInstalled(this)) {
            updateForegroundNotification(
                "Chưa cài mô hình Whisper tiny. Hãy mở ScamShield và tải mô hình một lần trước khi nghe."
            )
            Store.log(
                this,
                1,
                "Chưa có mô hình nhận dạng Whisper",
                "Cần tải mô hình Whisper tiny một lần; sau khi cài, nhận dạng tiếng Việt chạy offline."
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
        updateForegroundNotification("Đang nạp mô hình Whisper tiny tiếng Việt offline…")

        Thread({
            var createdModel: WhisperModel? = null
            var createdAudioRecord: AudioRecord? = null
            var createdAudioCallback: AudioManager.AudioRecordingCallback? = null
            try {
                val loadedModel = runBlocking {
                    Whisper.loadModel(this@ListenService, WhisperModelManager.modelFile(this@ListenService).absolutePath)
                }
                createdModel = loadedModel
                val loadedAudioRecord = createWhisperAudioRecord()
                createdAudioRecord = loadedAudioRecord
                val loadedAudioCallback = registerAudioRecordingCallback(loadedAudioRecord)
                createdAudioCallback = loadedAudioCallback
                val queue = ArrayBlockingQueue<ShortArray>(WHISPER_QUEUE_CAPACITY)

                val workerThread = Thread({
                    transcribeWhisperQueue(generation, loadedModel, queue)
                }, "ScamShield-WhisperInfer")
                val captureThread = Thread({
                    captureWhisperAudio(
                        generation,
                        loadedAudioRecord,
                        loadedAudioCallback,
                        queue
                    )
                }, "ScamShield-WhisperAudio")

                val accepted = synchronized(recognitionLock) {
                    if (generation == recognitionGeneration && running) {
                        whisperModel = loadedModel
                        whisperAudioRecord = loadedAudioRecord
                        audioRecordingCallback = loadedAudioCallback
                        whisperCaptureThread = captureThread
                        whisperWorkerThread = workerThread
                        whisperQueue = queue
                        audioInputSilenced = null
                        speechRecognizedSinceStart = false
                        recognitionStarting = false
                        true
                    } else {
                        false
                    }
                }

                if (!accepted) {
                    releaseWhisperLoadResources(loadedModel, loadedAudioRecord, loadedAudioCallback)
                    return@Thread
                }

                Log.i(
                    TAG,
                    "Whisper performance config: threads=$WHISPER_THREAD_COUNT, " +
                        "chunkSeconds=${WHISPER_CHUNK_SAMPLES / WHISPER_SAMPLE_RATE}, " +
                        "nearSilenceGate=meanAbs<$WHISPER_SILENCE_MEAN_ABS_THRESHOLD && peak<$WHISPER_SILENCE_PEAK_THRESHOLD"
                )
                updateForegroundNotification(
                    "Whisper đang nghe micro. Âm thanh được phân tích theo từng đoạn khoảng 8 giây."
                )
                workerThread.start()
                captureThread.start()
            } catch (error: Throwable) {
                synchronized(recognitionLock) {
                    if (generation == recognitionGeneration) {
                        recognitionStarting = false
                        running = false
                        whisperModel = null
                        whisperAudioRecord = null
                        audioRecordingCallback = null
                        whisperCaptureThread = null
                        whisperWorkerThread = null
                        whisperQueue = null
                    }
                }
                releaseWhisperLoadResources(createdModel, createdAudioRecord, createdAudioCallback)
                Log.e(TAG, "Could not load Whisper or initialize microphone", error)
                val message = error.localizedMessage ?: error.javaClass.simpleName
                updateForegroundNotification("Không khởi tạo được Whisper: " + message.take(100))
                Store.log(
                    this,
                    1,
                    "Không khởi tạo được Whisper",
                    message.take(300)
                )
            }
        }, "ScamShield-WhisperStart").apply {
            isDaemon = true
            start()
        }
    }

    private fun isCurrentCapture(generation: Int, record: AudioRecord): Boolean =
        synchronized(recognitionLock) {
            generation == recognitionGeneration &&
                running &&
                whisperAudioRecord === record
        }

    private fun captureWhisperAudio(
        generation: Int,
        record: AudioRecord,
        callback: AudioManager.AudioRecordingCallback?,
        queue: ArrayBlockingQueue<ShortArray>
    ) {
        var samplesInChunk = 0
        var chunk = ShortArray(WHISPER_CHUNK_SAMPLES)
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
                    "Đang thu âm cho Whisper. Mỗi đoạn khoảng 8 giây sẽ được nhận dạng offline."
                )
            }
            Log.i(TAG, "Whisper AudioRecord started; session=${record.audioSessionId}")

            while (isCurrentCapture(generation, record) && !Thread.currentThread().isInterrupted) {
                val samples = record.read(chunk, samplesInChunk, chunk.size - samplesInChunk)
                if (samples > 0) {
                    samplesInChunk += samples
                    if (samplesInChunk == chunk.size) {
                        val completedChunk = chunk
                        if (isNearSilence(completedChunk)) {
                            Log.i(TAG, "Skipped near-silent Whisper chunk (${completedChunk.size} samples)")
                        } else if (!queue.offer(completedChunk)) {
                            pendingChunk = completedChunk
                            samplesInChunk = 0
                            overloaded = true
                            Log.w(TAG, "Whisper inference queue is full; stopping capture to avoid unbounded lag")
                            updateForegroundNotification(
                                "Whisper đang xử lý chậm hơn tốc độ thu âm. ScamShield tạm dừng micro và hoàn tất các đoạn đã thu."
                            )
                            break
                        }
                        // Keep one second from the previous chunk so words at boundaries
                        // remain understandable. The transcript merger removes duplicated words.
                        chunk = ShortArray(WHISPER_CHUNK_SAMPLES)
                        System.arraycopy(
                            completedChunk,
                            completedChunk.size - WHISPER_OVERLAP_SAMPLES,
                            chunk,
                            0,
                            WHISPER_OVERLAP_SAMPLES
                        )
                        samplesInChunk = WHISPER_OVERLAP_SAMPLES
                        Log.i(TAG, "Whisper captured an 8-second audio chunk with 1s overlap; queued=" + queue.size)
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
                Log.e(TAG, "Whisper microphone capture failed", error)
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
                if (isNearSilence(pending)) {
                    Log.i(TAG, "Skipped near-silent pending Whisper chunk (${pending.size} samples)")
                } else {
                    enqueueWhisperChunk(queue, pending)
                }
            }
            if (samplesInChunk >= WHISPER_MIN_FINAL_SAMPLES) {
                val finalChunk = chunk.copyOf(samplesInChunk)
                if (isNearSilence(finalChunk)) {
                    Log.i(TAG, "Skipped near-silent final Whisper chunk (${finalChunk.size} samples)")
                } else {
                    enqueueWhisperChunk(queue, finalChunk)
                    Log.i(TAG, "Whisper queued final partial chunk (${samplesInChunk} samples)")
                }
            }
            enqueueWhisperChunk(queue, ShortArray(0))

            releaseWhisperAudioRecord(record, callback)
            val wasCurrent = synchronized(recognitionLock) {
                if (whisperAudioRecord === record && generation == recognitionGeneration) {
                    whisperAudioRecord = null
                    audioRecordingCallback = null
                    whisperCaptureThread = null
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
                    overloaded -> "Đã tạm dừng thu âm vì Whisper xử lý chậm. Đang hoàn tất phần âm thanh đã thu."
                    captureFailure != null -> "Thu âm đã dừng: " + captureFailure.take(80) + ". Whisper đang hoàn tất."
                    else -> "Đã dừng thu âm. Whisper đang xử lý nốt các đoạn đã ghi."
                }
                updateForegroundNotification(status)
            }
        }
    }

    /**
     * Very low-cost near-silence gate based on mean absolute PCM amplitude and peak.
     * It drops only near-digital-silence; an audible speech peak keeps the chunk.
     */
    private fun isNearSilence(samples: ShortArray): Boolean {
        if (samples.isEmpty()) return true
        var absoluteSum = 0L
        var peak = 0
        for (sample in samples) {
            val amplitude = kotlin.math.abs(sample.toInt())
            absoluteSum += amplitude.toLong()
            if (amplitude > peak) peak = amplitude
        }
        val meanAbsoluteAmplitude = absoluteSum / samples.size
        return meanAbsoluteAmplitude < WHISPER_SILENCE_MEAN_ABS_THRESHOLD &&
            peak < WHISPER_SILENCE_PEAK_THRESHOLD
    }

    private fun enqueueWhisperChunk(queue: ArrayBlockingQueue<ShortArray>, chunk: ShortArray) {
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

    private fun transcribeWhisperQueue(
        generation: Int,
        model: WhisperModel,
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
                val audioFile = File(cacheDir, "scamshield-whisper-${generation}-${chunkIndex}.wav")
                try {
                    writePcmWav(audioFile, samples)
                    val result = runBlocking {
                        Whisper.transcribe(
                            model,
                            audioFile.absolutePath,
                            WhisperConfig(
                                language = "vi",
                                translate = false,
                                threads = WHISPER_THREAD_COUNT,
                                printTimestamps = false
                            )
                        )
                    }
                    processedChunks += 1
                    val audioDurationMs = maxOf(
                        1L,
                        samples.size.toLong() * 1_000L / WHISPER_SAMPLE_RATE
                    )
                    val rtfTenths = result.processingTimeMs.toLong() * 10L / audioDurationMs
                    val rtfLabel = "${rtfTenths / 10L}.${rtfTenths % 10L}x"
                    Log.i(
                        TAG,
                        "Whisper chunk #${chunkIndex}: inference=${result.processingTimeMs}ms, " +
                            "audio=${audioDurationMs}ms, RTF=${rtfLabel}, threads=${WHISPER_THREAD_COUNT}, " +
                            "${result.text.length} chars, transcript=${diagnosticTranscriptPreview(result.text)}"
                    )
                    if (result.text.isNotBlank()) {
                        feedRecognizedText(result.text)
                    }
                } catch (error: Throwable) {
                    lastFailure = error.localizedMessage ?: error.javaClass.simpleName
                    Log.e(TAG, "Whisper transcription failed for chunk #${chunkIndex}", error)
                    updateForegroundNotification("Whisper gặp lỗi khi nhận dạng: " + lastFailure.take(90))
                } finally {
                    audioFile.delete()
                }
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "Whisper inference worker interrupted", error)
        } catch (error: Throwable) {
            Log.e(TAG, "Whisper inference worker failed", error)
            lastFailure = error.localizedMessage ?: error.javaClass.simpleName
        } finally {
            runCatching { Whisper.releaseModel(model) }
                .onFailure { Log.e(TAG, "Could not release Whisper model", it) }
            synchronized(recognitionLock) {
                if (whisperModel === model) whisperModel = null
                if (whisperWorkerThread === Thread.currentThread()) whisperWorkerThread = null
                if (whisperQueue === queue) whisperQueue = null
            }
            if (serviceAlive) {
                val status = when {
                    lastFailure != null -> "Whisper đã dừng sau lỗi: " + lastFailure.take(90)
                    processedChunks > 0 -> "Whisper đã nhận dạng xong " + processedChunks + " đoạn âm thanh."
                    else -> "Whisper đã dừng. Chưa có đoạn âm thanh đủ dài để nhận dạng."
                }
                updateForegroundNotification(status)
            }
        }
    }

    private fun writePcmWav(file: File, samples: ShortArray) {
        val dataBytes = samples.size * 2
        BufferedOutputStream(FileOutputStream(file)).use { output ->
            output.write("RIFF".toByteArray(Charsets.US_ASCII))
            writeWavInt(output, 36 + dataBytes)
            output.write("WAVE".toByteArray(Charsets.US_ASCII))
            output.write("fmt ".toByteArray(Charsets.US_ASCII))
            writeWavInt(output, 16)
            writeWavShort(output, 1) // PCM
            writeWavShort(output, 1) // mono
            writeWavInt(output, WHISPER_SAMPLE_RATE)
            writeWavInt(output, WHISPER_SAMPLE_RATE * 2)
            writeWavShort(output, 2)
            writeWavShort(output, 16)
            output.write("data".toByteArray(Charsets.US_ASCII))
            writeWavInt(output, dataBytes)
            samples.forEach { sample ->
                val value = sample.toInt()
                output.write(value and 0xff)
                output.write((value shr 8) and 0xff)
            }
        }
    }

    private fun writeWavInt(output: BufferedOutputStream, value: Int) {
        output.write(value and 0xff)
        output.write((value shr 8) and 0xff)
        output.write((value shr 16) and 0xff)
        output.write((value shr 24) and 0xff)
    }

    private fun writeWavShort(output: BufferedOutputStream, value: Int) {
        output.write(value and 0xff)
        output.write((value shr 8) and 0xff)
    }

    private fun releaseWhisperAudioRecord(
        record: AudioRecord?,
        callback: AudioManager.AudioRecordingCallback?
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && record != null && callback != null) {
            runCatching { record.unregisterAudioRecordingCallback(callback) }
                .onFailure { Log.w(TAG, "Could not unregister AudioRecord callback", it) }
        }
        runCatching { record?.release() }
            .onFailure { Log.w(TAG, "Could not release Whisper AudioRecord", it) }
    }

    private fun releaseWhisperLoadResources(
        model: WhisperModel?,
        record: AudioRecord?,
        callback: AudioManager.AudioRecordingCallback?
    ) {
        releaseWhisperAudioRecord(record, callback)
        model?.let {
            runCatching { Whisper.releaseModel(it) }
                .onFailure { error -> Log.w(TAG, "Could not release unused Whisper model", error) }
        }
    }

    /**
     * Merge exact word overlap between adjacent Whisper chunks so boundary audio can be
     * transcribed twice without duplicating the same words in the conversation context.
     */
    private fun mergeWhisperTranscript(previous: String, next: String): String {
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
     * Whisper produces a finalized transcript per chunk; the shared analyzer still owns
     * the single score and the single final verdict.
     */
    private fun feedRecognizedText(recognized: String) {
        val text = recognized.trim()
        if (text.isBlank()) return
        val now = SystemClock.elapsedRealtime()
        if (!speechRecognizedSinceStart) {
            speechRecognizedSinceStart = true
            if (audioInputSilenced != true) {
                updateForegroundNotification("Whisper đã nhận dạng lời nói. ScamShield đang phân tích trên thiết bị.")
            }
        }
        if (text == lastFinalTranscriptSegment && now - lastFinalTranscriptAt < 1_500L) return
        lastFinalTranscriptSegment = text
        lastFinalTranscriptAt = now

        // Keep the same 2,000-character context window as the on-device Logistic model.
        val fullText = mergeWhisperTranscript(transcriptBuffer, text).takeLast(2_000)
        transcriptBuffer = fullText
        queueCallAiSegment(text)

        val result = try {
            ScamDetector.analyzeConversation(fullText)
        } catch (error: Throwable) {
            Log.e(TAG, "On-device analysis failed for a Whisper transcript", error)
            updateForegroundNotification("Whisper đã nhận dạng lời nói nhưng ScamShield gặp lỗi khi phân tích.")
            return
        }

        Log.i(
            TAG,
            "Whisper final transcript (${text.length} chars): ${diagnosticTranscriptPreview(text)}"
        )
        Log.i(
            TAG,
            "On-device call analysis: score=${result.score}, live=${result.live}, " +
                "previousBest=$bestRiskLevel, reasons=${result.reasons.joinToString(" | ").take(500)}"
        )

        if (result.live >= 1 && result.live > bestRiskLevel) {
            bestRiskLevel = result.live
            val title = if (result.live == 2) {
                "🚨 CẢNH BÁO: cuộc gọi có dấu hiệu LỪA ĐẢO"
            } else {
                "⚠️ Cuộc gọi đáng ngờ"
            }
            runCatching { Alerter.fire(this, result.live) }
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
                    alertLevel = result.live
                )
            }.onFailure { Log.e(TAG, "Could not post call-risk notification", it) }
                .getOrDefault(false)

            Store.log(
                this,
                if (result.live == 2) 2 else 1,
                "Cuộc gọi đang diễn ra",
                result.reasons.joinToString(", ")
            )
            updateForegroundNotification(
                if (notificationShown) {
                    "Whisper phát cảnh báo cuộc gọi: ${result.score}/100. ${if (result.live == 2) "Nguy cơ cao." else "Cần xác minh."}"
                } else {
                    "Đã phát hiện dấu hiệu đáng ngờ (${result.score}/100); cảnh báo có thể đã được gộp do trùng lặp."
                }
            )
        } else {
            updateForegroundNotification(
                "Whisper đã phân tích lời nói: ${result.score}/100. Chưa đủ ngưỡng cảnh báo."
            )
        }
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
            running = false
            val oldRecord = whisperAudioRecord
            whisperModel = null
            whisperAudioRecord = null
            audioRecordingCallback = null
            whisperCaptureThread = null
            whisperWorkerThread = null
            whisperQueue = null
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
