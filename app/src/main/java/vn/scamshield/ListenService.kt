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
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.telephony.TelephonyManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import androidx.core.content.ContextCompat
import java.security.MessageDigest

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
        private const val KEY_OVERLAY_ONE_SHOT = "overlay_one_call_listen_armed"
        private const val KEY_CALL_AI_ENABLED = "call_ai_server_enabled"
        private const val KEY_CALL_AI_SERVER_CONSENT_PREFIX = "call_ai_server_consent_"
        private const val CHANNEL_ID = "listen"
        private const val NOTIFICATION_ID = 7

        private const val ACTION_MANUAL_START = "vn.scamshield.action.MANUAL_LISTEN_START"
        private const val ACTION_AUTO_ARM = "vn.scamshield.action.AUTO_LISTEN_ARM"
        private const val ACTION_OVERLAY_ARM_ONCE = "vn.scamshield.action.OVERLAY_LISTEN_ONE_CALL"
        private const val ACTION_STOP_ALL = "vn.scamshield.action.LISTEN_STOP_ALL"
        private const val ACTION_VOIP_START = "vn.scamshield.action.VOIP_LISTEN_START"
        private const val ACTION_VOIP_DETECTED = "vn.scamshield.action.VOIP_CALL_DETECTED"
        private const val ACTION_VOIP_END = "vn.scamshield.action.VOIP_CALL_ENDED"
        private const val EXTRA_VOIP_PACKAGE = "voip_call_package"
        private const val ACTION_PHONE_STATE = "android.intent.action.PHONE_STATE"

        @Volatile var running = false
            private set
        @Volatile var serviceAlive = false
            private set

        fun isAutoCallModeEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_ENABLED, false)

        fun isOverlayCallArmed(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_OVERLAY_ONE_SHOT, false)

        fun isCloudAiEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_CALL_AI_ENABLED, false)

        private fun callServerConsentCacheKey(context: Context, token: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(token.toByteArray(Charsets.UTF_8))
                .take(8)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return KEY_CALL_AI_SERVER_CONSENT_PREFIX + digest
        }

        fun setCloudAiEnabled(context: Context, enabled: Boolean) {
            val app = context.applicationContext
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_CALL_AI_ENABLED, enabled).apply()

            val token = Store.str(app, "token")
            if (token.isBlank()) return
            val cacheKey = callServerConsentCacheKey(app, token)
            Api.call(
                app,
                "POST",
                "/api/monitor/call-consent",
                JSONObject().put("enabled", enabled)
            ) { code, response ->
                val success = code in 200..299 && response?.optBoolean("ok", false) == true
                if (Store.str(app, "token") == token && isCloudAiEnabled(app) == enabled) {
                    Store.putFlag(app, cacheKey, enabled && success)
                }
                if (!success) {
                    Log.w(TAG, "Call AI consent sync failed: http=$code")
                }
            }
        }

        /** Chỉ gọi từ thao tác trực tiếp trong Activity đang hiển thị. */
        fun startManual(context: Context) {
            val intent = Intent(context, ListenService::class.java).setAction(ACTION_MANUAL_START)
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        /** Bật chế độ tự động liên tục từ màn hình chính. */
        fun armAutoCallMonitor(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_OVERLAY_ONE_SHOT, false).apply()
            val intent = Intent(context, ListenService::class.java).setAction(ACTION_AUTO_ARM)
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        /** Bật cho đúng một cuộc gọi; chỉ gọi từ Activity hiển thị do người dùng bấm nút nổi. */
        fun armOneCallFromOverlay(context: Context) {
            val app = context.applicationContext
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUTO_ENABLED, false)
                .putBoolean(KEY_OVERLAY_ONE_SHOT, true)
                .apply()
            val intent = Intent(app, ListenService::class.java).setAction(ACTION_OVERLAY_ARM_ONCE)
            ContextCompat.startForegroundService(app, intent)
        }

        /** Chỉ gọi sau khi người dùng bấm nút nghe trên thông báo cuộc gọi ứng dụng. */
        fun startVoipCall(context: Context, packageName: String) {
            val intent = Intent(context.applicationContext, ListenService::class.java)
                .setAction(ACTION_VOIP_START)
                .putExtra(EXTRA_VOIP_PACKAGE, packageName)
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        /** Giao diện Trợ năng chỉ chuyển trạng thái sang dịch vụ đã được người dùng bật sẵn. */
        fun onVoipCallDetected(context: Context, packageName: String) {
            if (!serviceAlive || !isAutoCallModeEnabled(context)) return
            val intent = Intent(context.applicationContext, ListenService::class.java)
                .setAction(ACTION_VOIP_DETECTED)
                .putExtra(EXTRA_VOIP_PACKAGE, packageName)
            runCatching { context.applicationContext.startService(intent) }
        }

        fun onVoipCallEnded(context: Context, packageName: String) {
            if (!serviceAlive) return
            val intent = Intent(context.applicationContext, ListenService::class.java)
                .setAction(ACTION_VOIP_END)
                .putExtra(EXTRA_VOIP_PACKAGE, packageName)
            runCatching { context.applicationContext.startService(intent) }
        }

        fun stopAll(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUTO_ENABLED, false)
                .putBoolean(KEY_OVERLAY_ONE_SHOT, false)
                .apply()
            context.stopService(Intent(context, ListenService::class.java))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var usingOnDeviceRecognizer = false
    private var autoCallMode = false
    private var oneShotCallMode = false
    private var manualMode = false
    private var voipCallMode = false
    private var voipCallPackage = ""
    private var callWasActive = false
    private var callWasRinging = false
    private var receiverRegistered = false
    private var transcriptBuffer = ""
    private var bestRiskLevel = 0
    private var restartTask: Runnable? = null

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
                oneShotCallMode = false
                voipCallMode = false
                voipCallPackage = ""
                callWasRinging = false
                getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_AUTO_ENABLED, true)
                    .putBoolean(KEY_OVERLAY_ONE_SHOT, false)
                    .apply()
                startAsForeground("Đang chờ cuộc gọi. Micro chỉ hoạt động khi cuộc gọi kết nối.")
                if (currentCallState() == TelephonyManager.CALL_STATE_OFFHOOK) {
                    handlePhoneState(TelephonyManager.EXTRA_STATE_OFFHOOK)
                } else {
                    stopRecognition()
                    updateForegroundNotification("Đã bật tự động nghe. Khi bắt máy, hãy bật loa ngoài.")
                }
                return START_STICKY
            }

            ACTION_OVERLAY_ARM_ONCE -> {
                autoCallMode = true
                oneShotCallMode = true
                manualMode = false
                voipCallMode = false
                voipCallPackage = ""
                callWasActive = false
                callWasRinging = false
                resetCallAiState()
                transcriptBuffer = ""
                bestRiskLevel = 0
                getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_AUTO_ENABLED, false)
                    .putBoolean(KEY_OVERLAY_ONE_SHOT, true)
                    .apply()
                startAsForeground("Đang chờ một cuộc gọi. Micro chưa mở; sẽ tự dừng sau cuộc gọi đó.")
                if (currentCallState() == TelephonyManager.CALL_STATE_OFFHOOK) {
                    handlePhoneState(TelephonyManager.EXTRA_STATE_OFFHOOK)
                } else if (currentCallState() == TelephonyManager.CALL_STATE_RINGING) {
                    handlePhoneState(TelephonyManager.EXTRA_STATE_RINGING)
                } else {
                    stopRecognition()
                    updateForegroundNotification("Đang chờ một cuộc gọi. Micro chỉ mở khi bạn bắt máy.")
                }
                return START_STICKY
            }

            ACTION_MANUAL_START -> {
                autoCallMode = false
                oneShotCallMode = false
                manualMode = true
                voipCallMode = false
                voipCallPackage = ""
                getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_AUTO_ENABLED, false)
                    .putBoolean(KEY_OVERLAY_ONE_SHOT, false)
                    .apply()
                callWasActive = currentCallState() == TelephonyManager.CALL_STATE_OFFHOOK
                resetCallAiState()
                startAsForeground("Đang nghe thủ công. Hãy bật loa ngoài để nhận lời thoại phía bên kia.")
                startRecognition()
                return START_NOT_STICKY
            }

            ACTION_STOP_ALL -> {
                autoCallMode = false
                oneShotCallMode = false
                manualMode = false
                voipCallMode = false
                voipCallPackage = ""
                callWasRinging = false
                getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_AUTO_ENABLED, false)
                    .putBoolean(KEY_OVERLAY_ONE_SHOT, false)
                    .apply()
                flushCallAiContext()
                stopRecognition()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_VOIP_START -> {
                autoCallMode = false
                oneShotCallMode = false
                manualMode = false
                voipCallMode = true
                voipCallPackage = intent.getStringExtra(EXTRA_VOIP_PACKAGE).orEmpty()
                resetCallAiState()
                transcriptBuffer = ""
                bestRiskLevel = 0
                startAsForeground(
                    "Đang nghe cuộc gọi trong ${VoipCallMonitor.appName(voipCallPackage)}. Hãy bật loa ngoài."
                )
                startRecognition()
                return START_NOT_STICKY
            }

            ACTION_VOIP_DETECTED -> {
                if (!isAutoCallModeEnabled(this) || !serviceAlive) {
                    return if (autoCallMode) START_STICKY else START_NOT_STICKY
                }
                autoCallMode = true
                oneShotCallMode = false
                manualMode = false
                voipCallMode = true
                voipCallPackage = intent.getStringExtra(EXTRA_VOIP_PACKAGE).orEmpty()
                resetCallAiState()
                transcriptBuffer = ""
                bestRiskLevel = 0
                startAsForeground(
                    "Đã phát hiện cuộc gọi trong ${VoipCallMonitor.appName(voipCallPackage)}. Đang nhận dạng lời thoại."
                )
                startRecognition()
                return START_STICKY
            }

            ACTION_VOIP_END -> {
                val endedPackage = intent.getStringExtra(EXTRA_VOIP_PACKAGE).orEmpty()
                if (voipCallMode && (endedPackage.isBlank() || endedPackage == voipCallPackage)) {
                    voipCallMode = false
                    voipCallPackage = ""
                    flushCallAiContext()
                    stopRecognition()
                    transcriptBuffer = ""
                    bestRiskLevel = 0
                    if (autoCallMode && isAutoCallModeEnabled(this)) {
                        updateForegroundNotification(
                            "Cuộc gọi ứng dụng đã kết thúc. ScamShield tiếp tục chờ cuộc gọi khác."
                        )
                        return START_STICKY
                    }
                    stopForeground(true)
                    stopSelf()
                    return START_NOT_STICKY
                }
                return if (autoCallMode) START_STICKY else START_NOT_STICKY
            }

            ACTION_PHONE_STATE -> {
                val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
                if (!state.isNullOrBlank()) handlePhoneState(state)
                return if (autoCallMode) START_STICKY else START_NOT_STICKY
            }

            null -> {
                // START_STICKY có thể khôi phục dịch vụ sau khi tiến trình bị hệ thống thu hồi.
                if (isOverlayCallArmed(this) || isAutoCallModeEnabled(this)) {
                    oneShotCallMode = isOverlayCallArmed(this)
                    autoCallMode = true
                    manualMode = false
                    startAsForeground(
                        if (oneShotCallMode) "Đang chờ một cuộc gọi. Micro chưa được mở."
                        else "Đang chờ cuộc gọi. Micro chưa được mở."
                    )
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
                callWasRinging = true
                if (autoCallMode) {
                    updateForegroundNotification("Có cuộc gọi đến. ScamShield sẽ bắt đầu khi bạn bắt máy.")
                }
            }

            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                if (actualState != TelephonyManager.CALL_STATE_OFFHOOK) return
                val isNewCall = !callWasActive
                callWasActive = true
                callWasRinging = false
                if (autoCallMode || manualMode) {
                    if (isNewCall) {
                        transcriptBuffer = ""
                        bestRiskLevel = 0
                        resetCallAiState()
                    }
                    startRecognition()
                }
            }

            TelephonyManager.EXTRA_STATE_IDLE -> {
                if (actualState != TelephonyManager.CALL_STATE_IDLE) return
                val justFinished = callWasActive || (oneShotCallMode && callWasRinging)
                if (justFinished) {
                    callWasActive = false
                    callWasRinging = false
                    flushCallAiContext()
                    stopRecognition()
                    transcriptBuffer = ""
                    bestRiskLevel = 0
                    if (oneShotCallMode) {
                        // Bản chọn từ robot chỉ giám sát một cuộc gọi rồi tự dừng.
                        oneShotCallMode = false
                        autoCallMode = false
                        manualMode = false
                        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                            .edit()
                            .putBoolean(KEY_AUTO_ENABLED, false)
                            .putBoolean(KEY_OVERLAY_ONE_SHOT, false)
                            .apply()
                        stopForeground(true)
                        stopSelf()
                    } else if (autoCallMode) {
                        updateForegroundNotification("Cuộc gọi đã kết thúc. Chế độ tự động vẫn đang chờ cuộc gọi tiếp theo.")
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

    private fun startRecognition() {
        if (running) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            updateForegroundNotification("Thiết bị chưa có dịch vụ nhận dạng giọng nói. Hãy cài hoặc bật dịch vụ nhận dạng.")
            Store.log(this, 1, "Không có dịch vụ nhận dạng giọng nói", "SpeechRecognizer không khả dụng trên thiết bị.")
            return
        }

        try {
            if (recognizer == null) {
                usingOnDeviceRecognizer =
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
                recognizer = if (usingOnDeviceRecognizer) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(this)
                }
                recognizer?.setRecognitionListener(recognitionListener)
            }

            running = true
            val modeText = if (usingOnDeviceRecognizer) {
                "Đang nhận dạng tiếng Việt trên thiết bị. Hãy bật loa ngoài."
            } else {
                "Đang nghe qua micro; yêu cầu nhận dạng ưu tiên ngoại tuyến nếu dịch vụ hỗ trợ. Hãy bật loa ngoài."
            }
            updateForegroundNotification(modeText)
            startRecognitionSession()
        } catch (error: SecurityException) {
            running = false
            updateForegroundNotification("Không có quyền micro. Mở ScamShield và cấp quyền micro để tiếp tục.")
            Log.e(TAG, "Microphone permission or foreground-service access denied", error)
        } catch (error: Exception) {
            running = false
            updateForegroundNotification("Không khởi động được nhận dạng giọng nói: " + (error.message ?: "lỗi không xác định"))
            Log.e(TAG, "Could not start speech recognition", error)
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            Log.d(TAG, "Speech recognizer ready")
        }

        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit

        override fun onResults(results: Bundle?) {
            feed(results, false)
            scheduleRecognitionRestart(350L)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            feed(partialResults, true)
        }

        override fun onError(error: Int) {
            if (!running) return
            Log.w(TAG, "Speech recognition error code=" + error)
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                running = false
                updateForegroundNotification("Android không cấp quyền micro cho dịch vụ. Hãy mở ScamShield để kiểm tra quyền.")
                return
            }
            if (usingOnDeviceRecognizer &&
                (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
            ) {
                running = false
                updateForegroundNotification("Thiết bị chưa có gói nhận dạng tiếng Việt ngoại tuyến. Hãy cài gói tiếng Việt nếu thiết bị hỗ trợ.")
                Store.log(this@ListenService, 1, "Thiếu gói giọng nói ngoại tuyến", "Trình nhận dạng trên thiết bị không hỗ trợ tiếng Việt hoặc chưa có dữ liệu ngôn ngữ.")
                disposeRecognizer()
                return
            }
            scheduleRecognitionRestart(if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1000L else 700L)
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun startRecognitionSession() {
        if (!running) return
        val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)

        try {
            recognizer?.startListening(request)
        } catch (error: Exception) {
            Log.w(TAG, "startListening failed; scheduling retry", error)
            scheduleRecognitionRestart(900L)
        }
    }

    private fun scheduleRecognitionRestart(delayMs: Long) {
        if (!running) return
        restartTask?.let(handler::removeCallbacks)
        val task = Runnable {
            restartTask = null
            if (running) startRecognitionSession()
        }
        restartTask = task
        handler.postDelayed(task, delayMs)
    }

    private fun feed(bundle: Bundle?, partial: Boolean) {
        val recognized = bundle
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: return

        val fullText = (transcriptBuffer + " " + recognized).trim().takeLast(700)
        if (!partial) {
            transcriptBuffer = fullText
            queueCallAiSegment(recognized)
        }

        val callRuleResult = CallRiskRules.analyze(fullText)
        val suppressLegacyWarning = CallRiskRules.shouldSuppressLegacyWarning(fullText, callRuleResult)
        val existingResult = if (suppressLegacyWarning) null else ScamDetector.analyze(fullText)
        val result = CallRiskResult(
            score = maxOf(existingResult?.score ?: 0, callRuleResult.score),
            reasons = (existingResult?.reasons.orEmpty() + callRuleResult.reasons).distinct()
        )
        FloatingSafetyStatus.updateCall(
            this,
            result.score,
            result.live,
            result.reasons.joinToString(" · ").ifBlank {
                "Chưa thấy dấu hiệu rủi ro nổi bật trong lời thoại vừa nhận dạng."
            },
            "Lời thoại cuộc gọi tại máy"
        )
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
                    ". Hãy dừng trao đổi, xác minh qua kênh chính thức và không cung cấp mã xác thực hoặc chuyển tiền."
            )
            Store.log(
                this,
                if (result.live == 2) 2 else 1,
                "Cuộc gọi đang diễn ra",
                result.reasons.joinToString(", ")
            )
            FloatingSafetyStatus.updateCall(
                this,
                result.score,
                result.live,
                result.reasons.joinToString(" · "),
                "Lời thoại cuộc gọi tại máy"
            )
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
        val observedAt = System.currentTimeMillis()
        aiCallMessages += JSONObject()
            .put("sender", "Lời thoại thu qua micro" + voipCallPackage.takeIf { it.isNotBlank() }?.let { " · " + VoipCallMonitor.appName(it) }.orEmpty())
            .put("sender_role", "UNKNOWN")
            .put("sender_confidence", 0.0)
            .put("source", "call")
            .put("text", safeText.take(480))
            .put("timestamp", observedAt)
            .put("observed_at", observedAt)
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

    private fun ensureCallServerConsent(onReady: (Boolean) -> Unit) {
        val token = Store.str(this, "token")
        if (token.isBlank() || !isCloudAiEnabled(this)) {
            onReady(false)
            return
        }

        val cacheKey = callServerConsentCacheKey(this, token)
        if (Store.flag(this, cacheKey)) {
            onReady(Store.str(this, "token") == token && isCloudAiEnabled(this))
            return
        }

        Api.call(
            this,
            "POST",
            "/api/monitor/call-consent",
            JSONObject().put("enabled", true)
        ) { code, response ->
            val serverEnabled = code in 200..299 && response?.optBoolean("ok", false) == true
            val stillAllowed = serverEnabled &&
                Store.str(this, "token") == token &&
                isCloudAiEnabled(this)
            Store.putFlag(this, cacheKey, stillAllowed)
            if (!serverEnabled) {
                Log.w(TAG, "Call transcript consent was not confirmed by server: http=$code")
            }
            onReady(stillAllowed)
        }
    }

    private fun sendCallAiContext() {
        if (!isCloudAiEnabled(this) || Store.str(this, "token").isBlank() || aiCallMessages.isEmpty()) return
        if (aiRequestInFlight) {
            val latestTimestamp = aiCallMessages.lastOrNull()?.optLong("timestamp") ?: 0L
            if (latestTimestamp > aiSubmittedLatestTimestamp) aiUploadDirty = true
            return
        }
        aiRequestInFlight = true

        // Chỉ gửi transcript sau khi server xác nhận quyền đồng ý riêng cho cuộc gọi.
        ensureCallServerConsent { consentReady ->
            if (!consentReady || !isCloudAiEnabled(this) || Store.str(this, "token").isBlank()) {
                aiRequestInFlight = false
                updateForegroundNotification(
                    "Chưa gửi lời thoại: chưa xác nhận được quyền đồng ý trên AI server."
                )
                return@ensureCallServerConsent
            }

            val messages = JSONArray()
            aiCallMessages.forEach { messages.put(JSONObject(it.toString())) }
            val payload = JSONObject()
                .put("source", "call")
                .put("call_app", VoipCallMonitor.appName(voipCallPackage))
                .put("messages", messages)
                .put("memory", JSONObject(aiMemory.toString()))
            aiSubmittedLatestTimestamp = aiCallMessages.lastOrNull()?.optLong("timestamp") ?: 0L

            Api.call(this, "POST", "/api/monitor/call-conversation", payload) { code, response ->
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
                                if (evidence.isNotEmpty()) append("\\nBằng chứng: ").append(evidence.joinToString("; "))
                                if (action.isNotBlank()) append("\\nKhuyến nghị: ").append(action)
                                append("\\nKhông cung cấp mã xác thực hoặc chuyển tiền khi chưa xác minh.")
                            }.take(900)
                            Alerter.fire(this, level)
                            Notifier.show(this, title, detail)
                            Store.log(this, level, title, detail)
                        }
                    } else {
                        aiBestRiskLevel = maxOf(aiBestRiskLevel, level)
                    }
                    FloatingSafetyStatus.updateAi(
                        this,
                        score,
                        response.optString("summary").take(600).ifBlank {
                            "AI đã phân tích lời thoại cuộc gọi."
                        },
                        "AI phân tích cuộc gọi"
                    )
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

    private fun stopRecognition() {
        running = false
        restartTask?.let(handler::removeCallbacks)
        restartTask = null
        disposeRecognizer()
    }

    private fun disposeRecognizer() {
        try {
            recognizer?.cancel()
        } catch (_: Exception) {
        }
        try {
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
        usingOnDeviceRecognizer = false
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
