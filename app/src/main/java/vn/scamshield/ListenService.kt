package vn.scamshield

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.LinkedHashMap
import java.util.Locale
import kotlin.math.min

private val SPEECH_TOKEN_REGEX = Regex("[\\p{L}\\p{N}]+")
private val SPEECH_NON_WORD_REGEX = Regex("[^a-z0-9]+")
private val SPEECH_WHITESPACE_REGEX = Regex("\\s+")

/**
 * Nghe lời thoại qua loa ngoài, chuyển thành văn bản tiếng Việt và kiểm tra rủi ro.
 *
 * - Partial results chỉ được phân tích khi đủ ổn định hoặc có confidence cao.
 * - Final results được gộp với phần trước bằng overlap token để không nhân đôi câu.
 * - Confidence thấp bị loại; confidence không được dịch vụ cung cấp vẫn được xử lý ở final.
 * - Lỗi tạm thời được retry có backoff; lỗi quyền dừng dịch vụ rõ ràng.
 * - Cảnh báo được khử trùng theo mức + nhóm dấu hiệu trong một phiên nghe.
 */
class ListenService : Service() {
    companion object {
        @Volatile var running = false
        private const val TAG = "ScamShieldVoice"
        private const val CHANNEL_ID = "listen"
        private const val FOREGROUND_ID = 7

        private const val MAX_TRANSCRIPT_CHARS = 1200
        private const val FINAL_CONFIDENCE_MIN = 0.35f
        private const val PARTIAL_CONFIDENCE_MIN = 0.62f
        private const val PARTIAL_STABLE_COUNT = 2
        private const val SAME_LEVEL_ALERT_COOLDOWN_MS = 20_000L
        private const val DUPLICATE_SEGMENT_TTL_MS = 45_000L
        private const val MAX_TRACKED_KEYS = 80
    }

    private data class Candidate(
        val text: String,
        val confidence: Float?
    )

    private var recognizer: SpeechRecognizer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var listening = false
    private var restartTask: Runnable? = null
    private var consecutiveErrors = 0
    private var lastServiceErrorNoticeAt = 0L

    private var transcript = ""
    private var lastAnalyzedText = ""
    private var lastPartialKey = ""
    private var stablePartialCount = 0
    private var highestAlertLevel = 0
    private var lastAlertAt = 0L

    private val recentSegments = LinkedHashMap<String, Long>()
    private val alertedSignatures = LinkedHashMap<String, Long>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopPendingRestart()
        destroyRecognizer()
        resetSession()
        running = true

        showForegroundNotification()

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            failAndStop(
                "Chưa có quyền microphone",
                "Bạn cần cấp quyền Microphone cho ScamShield rồi bật lại tính năng nghe cuộc gọi."
            )
            return START_NOT_STICKY
        }

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            failAndStop(
                "Không có dịch vụ nhận dạng giọng nói",
                "Thiết bị chưa có dịch vụ nhận dạng giọng nói tương thích. Hãy kiểm tra dịch vụ nhận dạng tiếng nói trong cài đặt Android."
            )
            return START_NOT_STICKY
        }

        scheduleListening(250L)
        return START_NOT_STICKY
    }

    private fun showForegroundNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Đang nghe cuộc gọi",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("🎙️ ScamShield đang nghe cuộc gọi")
            .setContentText("Hãy bật loa ngoài. ScamShield sẽ phân tích lời thoại và cảnh báo khi cần.")
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(FOREGROUND_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(FOREGROUND_ID, notification)
        }
    }

    private fun resetSession() {
        transcript = ""
        lastAnalyzedText = ""
        lastPartialKey = ""
        stablePartialCount = 0
        highestAlertLevel = 0
        lastAlertAt = 0L
        consecutiveErrors = 0
        lastServiceErrorNoticeAt = 0L
        recentSegments.clear()
        alertedSignatures.clear()
        listening = false
    }

    private fun scheduleListening(delayMs: Long, recreateRecognizer: Boolean = false) {
        if (!running) return
        stopPendingRestart()
        val task = Runnable {
            restartTask = null
            if (!running) return@Runnable
            if (recreateRecognizer) destroyRecognizer()
            startListening()
        }
        restartTask = task
        handler.postDelayed(task, delayMs.coerceAtLeast(0L))
    }

    private fun stopPendingRestart() {
        restartTask?.let(handler::removeCallbacks)
        restartTask = null
    }

    private fun startListening() {
        if (!running || listening) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            failAndStop(
                "Không còn quyền microphone",
                "Android đã thu hồi quyền Microphone. Hãy cấp lại quyền rồi bật nghe cuộc gọi."
            )
            return
        }

        try {
            val speechRecognizer = recognizer ?: createRecognizer() ?: run {
                handleStartFailure(IllegalStateException("Không tạo được bộ nhận dạng giọng nói"))
                return
            }

            val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "vi-VN")
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 850L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 450L)

            // SpeechRecognizer calls must be made on the main thread.
            speechRecognizer.startListening(request)
            listening = true
        } catch (e: SecurityException) {
            failAndStop(
                "Không có quyền microphone",
                "Android không cho phép truy cập microphone. Hãy kiểm tra lại quyền Microphone."
            )
        } catch (e: Exception) {
            Log.w(TAG, "startListening failed", e)
            listening = false
            handleStartFailure(e)
        }
    }

    private fun createRecognizer(): SpeechRecognizer? {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return null
        return try {
            SpeechRecognizer.createSpeechRecognizer(this).also { created ->
                created.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        listening = true
                        consecutiveErrors = 0
                    }

                    override fun onBeginningOfSpeech() {
                        listening = true
                    }

                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit

                    override fun onEndOfSpeech() {
                        // Keep the session marked active until onResults/onError arrives.
                    }

                    override fun onError(error: Int) {
                        listening = false
                        handleRecognitionError(error)
                    }

                    override fun onResults(results: Bundle?) {
                        listening = false
                        handleRecognitionBundle(results, isPartial = false)
                        consecutiveErrors = 0
                        scheduleListening(300L)
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        handleRecognitionBundle(partialResults, isPartial = true)
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })
            }.also {
                recognizer = it
            }
        } catch (e: Exception) {
            Log.w(TAG, "createSpeechRecognizer failed", e)
            recognizer = null
            null
        }
    }

    private fun handleRecognitionBundle(bundle: Bundle?, isPartial: Boolean) {
        val candidate = selectCandidate(bundle) ?: return
        val normalized = normalizeForComparison(candidate.text)
        if (normalized.isBlank()) return

        if (isPartial) {
            if (candidate.confidence != null && candidate.confidence < PARTIAL_CONFIDENCE_MIN) {
                Log.d(TAG, "Ignore low-confidence partial result: ${candidate.confidence}")
                return
            }

            if (normalized == lastPartialKey) {
                stablePartialCount++
            } else {
                lastPartialKey = normalized
                stablePartialCount = 1
            }

            val confidenceIsStrong = candidate.confidence != null &&
                candidate.confidence >= PARTIAL_CONFIDENCE_MIN
            if (!confidenceIsStrong && stablePartialCount < PARTIAL_STABLE_COUNT) return

            val preview = mergeTranscript(transcript, candidate.text)
            analyzeTranscript(preview, isFinal = false)
            return
        }

        lastPartialKey = ""
        stablePartialCount = 0

        if (candidate.confidence != null && candidate.confidence < FINAL_CONFIDENCE_MIN) {
            Log.d(TAG, "Ignore low-confidence final result: ${candidate.confidence}")
            return
        }

        if (isDuplicateSegment(normalized)) {
            Log.d(TAG, "Ignore duplicate final segment")
            return
        }

        val merged = mergeTranscript(transcript, candidate.text)
        if (normalizeForComparison(merged) == normalizeForComparison(transcript)) return

        transcript = merged.takeLast(MAX_TRANSCRIPT_CHARS)
        analyzeTranscript(transcript, isFinal = true)
    }

    private fun selectCandidate(bundle: Bundle?): Candidate? {
        val values = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?: return null
        val confidenceScores = bundle.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
        return values.mapIndexedNotNull { index, raw ->
            val value = raw.trim()
            if (value.isBlank()) return@mapIndexedNotNull null
            val score = confidenceScores?.getOrNull(index)?.takeIf {
                it.isFinite() && it >= 0f && it <= 1f
            }
            Candidate(value, score)
        }.maxByOrNull { it.confidence ?: -1f }
    }

    private fun mergeTranscript(existing: String, incoming: String): String {
        val oldText = existing.trim()
        val newText = incoming.trim()
        if (oldText.isBlank()) return newText.takeLast(MAX_TRANSCRIPT_CHARS)
        if (newText.isBlank()) return oldText

        val oldNormalized = normalizeForComparison(oldText)
        val newNormalized = normalizeForComparison(newText)
        if (oldNormalized == newNormalized || oldNormalized.endsWith(" $newNormalized")) return oldText

        val oldTokens = SPEECH_TOKEN_REGEX.findAll(oldText).map { it.value }.toList()
        val newTokens = SPEECH_TOKEN_REGEX.findAll(newText).map { it.value }.toList()
        if (oldTokens.isEmpty() || newTokens.isEmpty()) return (oldText + " " + newText).takeLast(MAX_TRANSCRIPT_CHARS)

        val oldNormTokens = oldTokens.map(::normalizeForComparison)
        val newNormTokens = newTokens.map(::normalizeForComparison)

        // If this recognition result contains the previous transcript plus more words,
        // prefer the expanded result instead of appending the previous words twice.
        if (newNormTokens.size > oldNormTokens.size &&
            newNormTokens.take(oldNormTokens.size) == oldNormTokens
        ) {
            return newText.takeLast(MAX_TRANSCRIPT_CHARS)
        }

        val maxOverlap = min(24, min(oldNormTokens.size, newNormTokens.size))
        var overlap = maxOverlap
        while (overlap > 0) {
            if (oldNormTokens.takeLast(overlap) == newNormTokens.take(overlap)) break
            overlap--
        }

        val remainder = newTokens.drop(overlap)
        if (remainder.isEmpty()) return oldText
        return (oldText + " " + remainder.joinToString(" ")).takeLast(MAX_TRANSCRIPT_CHARS)
    }

    private fun isDuplicateSegment(normalized: String): Boolean {
        val now = System.currentTimeMillis()
        val iterator = recentSegments.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value > DUPLICATE_SEGMENT_TTL_MS) iterator.remove()
        }
        if (recentSegments.containsKey(normalized)) return true
        recentSegments[normalized] = now
        trimMap(recentSegments)
        return false
    }

    private fun analyzeTranscript(text: String, isFinal: Boolean) {
        if (!running || text.isBlank()) return
        val key = normalizeForComparison(text)
        if (key.isBlank() || key == lastAnalyzedText) return
        lastAnalyzedText = key

        val result = try {
            ScamDetector.analyze(text)
        } catch (e: Exception) {
            Log.e(TAG, "Transcript analysis failed", e)
            return
        }

        if (result.live < 1) return
        alertOnce(result, isFinal)
    }

    private fun alertOnce(result: Result, isFinal: Boolean) {
        val level = result.live
        val reasonKey = result.reasons
            .map(::normalizeForComparison)
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
            .joinToString("|")
        if (reasonKey.isBlank()) return

        val signature = "$level|$reasonKey"
        if (alertedSignatures.containsKey(signature)) return

        val now = System.currentTimeMillis()
        val escalated = level > highestAlertLevel
        if (level < highestAlertLevel) return
        if (!escalated && lastAlertAt > 0L &&
            now - lastAlertAt < SAME_LEVEL_ALERT_COOLDOWN_MS
        ) {
            Log.d(TAG, "Suppress same-level alert inside cooldown")
            return
        }

        alertedSignatures[signature] = now
        trimMap(alertedSignatures)
        highestAlertLevel = maxOf(highestAlertLevel, level)
        lastAlertAt = now

        val title = if (level >= 2) {
            "🚨 CẢNH BÁO: cuộc gọi có dấu hiệu LỪA ĐẢO"
        } else {
            "⚠️ Cuộc gọi đáng ngờ"
        }
        val detail = result.reasons.joinToString(", ") +
            if (isFinal) ". Hãy dừng lại, không đọc OTP và không chuyển tiền!" 
            else ". ScamShield đang kiểm tra lời thoại; hãy thận trọng và chưa làm theo yêu cầu."

        Alerter.fire(this, level)
        Notifier.show(this, title, detail)
        Store.log(
            this,
            if (level >= 2) 2 else 1,
            "Cuộc gọi đang diễn ra",
            detail
        )
    }

    private fun handleRecognitionError(error: Int) {
        if (!running) return
        lastPartialKey = ""
        stablePartialCount = 0

        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            failAndStop(
                "Không có quyền microphone",
                "Android không cấp quyền microphone cho ScamShield. Hãy cấp quyền rồi bật nghe lại."
            )
            return
        }

        // No speech in a segment is normal when the caller pauses.
        if (error == SpeechRecognizer.ERROR_NO_MATCH ||
            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
        ) {
            consecutiveErrors = 0
            scheduleListening(350L)
            return
        }

        consecutiveErrors++
        val recreate = error == SpeechRecognizer.ERROR_CLIENT ||
            error == SpeechRecognizer.ERROR_AUDIO ||
            error == SpeechRecognizer.ERROR_NETWORK ||
            error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
            error == SpeechRecognizer.ERROR_SERVER ||
            error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY

        val delayMs = when {
            error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1200L
            else -> (500L * (1L shl min(consecutiveErrors - 1, 4))).coerceAtMost(8000L)
        }

        Log.w(TAG, "Speech recognition error=$error; retry=$delayMs ms; recreate=$recreate")
        maybeNotifyRecognitionProblem(error)
        scheduleListening(delayMs, recreateRecognizer = recreate)
    }

    private fun handleStartFailure(error: Exception) {
        consecutiveErrors++
        Log.w(TAG, "Could not start speech recognition", error)
        maybeNotifyRecognitionProblem(SpeechRecognizer.ERROR_CLIENT)
        val delayMs = (700L * (1L shl min(consecutiveErrors - 1, 4))).coerceAtMost(10_000L)
        scheduleListening(delayMs, recreateRecognizer = true)
    }

    private fun maybeNotifyRecognitionProblem(error: Int) {
        val now = System.currentTimeMillis()
        if (consecutiveErrors < 3 || now - lastServiceErrorNoticeAt < 60_000L) return
        lastServiceErrorNoticeAt = now
        Notifier.show(
            this,
            "ScamShield đang gặp lỗi nhận dạng giọng nói",
            errorMessage(error) + " Ứng dụng sẽ tự thử kết nối lại."
        )
    }

    private fun errorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Nguồn âm thanh gặp lỗi hoặc đang bị ứng dụng khác sử dụng."
        SpeechRecognizer.ERROR_CLIENT -> "Dịch vụ nhận dạng gặp lỗi ở phía ứng dụng."
        SpeechRecognizer.ERROR_NETWORK -> "Kết nối mạng của dịch vụ nhận dạng không ổn định."
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Dịch vụ nhận dạng phản hồi quá chậm."
        SpeechRecognizer.ERROR_SERVER -> "Máy chủ nhận dạng giọng nói tạm thời không phản hồi."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Dịch vụ nhận dạng đang bận."
        else -> "Không nhận được kết quả nhận dạng hợp lệ."
    }

    private fun failAndStop(title: String, detail: String) {
        running = false
        listening = false
        stopPendingRestart()
        Notifier.show(this, title, detail)
        stopSelf()
    }

    private fun destroyRecognizer() {
        val old = recognizer
        recognizer = null
        listening = false
        try {
            old?.cancel()
        } catch (_: Exception) {
        }
        try {
            old?.destroy()
        } catch (_: Exception) {
        }
    }

    private fun normalizeForComparison(text: String): String =
        ScamDetector.norm(text)
            .lowercase(Locale.ROOT)
            .replace(SPEECH_NON_WORD_REGEX, " ")
            .trim()
            .replace(SPEECH_WHITESPACE_REGEX, " ")

    private fun trimMap(map: LinkedHashMap<String, Long>) {
        while (map.size > MAX_TRACKED_KEYS) {
            val iterator = map.entries.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            } else break
        }
    }

    override fun onDestroy() {
        running = false
        listening = false
        stopPendingRestart()
        handler.removeCallbacksAndMessages(null)
        Overlay.hide(this)
        destroyRecognizer()
        recentSegments.clear()
        alertedSignatures.clear()
        super.onDestroy()
    }

}
