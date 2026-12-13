package vn.scamshield

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Phân tích ngữ cảnh cho tính năng Theo dõi chat.
 * Chỉ chạy sau khi người dùng bật đồng ý; tin nhắn và hàng đợi được giữ trên thiết bị.
 */
object ConversationAiMonitor {
    private const val ENABLED_KEY = "chat_monitor_gemini_auto"
    private const val DEBOUNCE_MS = 15_000L
    private const val THREAD_COOLDOWN_MS = 45_000L
    private const val GLOBAL_COOLDOWN_MS = 5_000L
    private const val MESSAGE_LIMIT = 12
    private const val MIN_INCOMING_SENDER_CONFIDENCE = 0.80
    private const val TRANSCRIPT_CHAR_LIMIT = 4_500
    private val chatUrlPattern = Regex("""(?i)\b(?:https?://|www\.)\S+""")
    private const val WORK_TAG = "scamshield-conversation-ai"
    private const val RETRY_DELAY_SECONDS = 25L
    private const val PENDING_PREFIX = "monitor_ai_pending_"
    private const val ERROR_PREFIX = "monitor_ai_pending_error_"
    private const val TAG = "ScamShieldAIQueue"

    enum class QueueResult { DONE, RETRY }

    fun isEnabled(c: Context): Boolean = Store.flag(c, ENABLED_KEY) || AiOnlyExperiment.isEnabled(c)

    fun setEnabled(c: Context, enabled: Boolean) {
        Store.putFlag(c, ENABLED_KEY, enabled)
        syncServerConsent(c, enabled || AiOnlyExperiment.isEnabled(c))
        if (!enabled && !AiOnlyExperiment.isEnabled(c)) {
            WorkManager.getInstance(c.applicationContext).cancelAllWorkByTag(WORK_TAG)
            MonitorStore.targets(c).forEach { target ->
                MonitorStore.conversationKeys(c, target.id).forEach { key ->
                    setPending(c, target.id, key, false)
                }
            }
        }
    }

    private fun serverConsentCacheKey(c: Context): String {
        val tokenHash = sha256(Store.str(c, "token")).take(16)
        return "monitor_ai_server_consent_$tokenHash"
    }

    /** Đồng bộ lựa chọn đồng ý với cờ monitor_settings mà server bắt buộc kiểm tra. */
    fun syncServerConsent(c: Context, enabled: Boolean) {
        if (Store.str(c, "token").isBlank()) return
        Api.call(c, "POST", "/api/monitor/consent", JSONObject().put("enabled", enabled)) { code, response ->
            val success = code in 200..299 && response?.optBoolean("ok", false) == true
            Store.putFlag(c, serverConsentCacheKey(c), success && enabled)
            if (!success) Log.w(TAG, "Server monitor consent sync failed: http=$code")
        }
    }

    /** Gọi trước khi gửi transcript, phòng trường hợp consent async chưa kịp đồng bộ. */
    fun ensureServerConsentBlocking(c: Context): Boolean {
        if (Store.str(c, "token").isBlank()) return false
        val cacheKey = serverConsentCacheKey(c)
        if (Store.flag(c, cacheKey)) return true
        val (code, response) = Api.callBlocking(
            c, "POST", "/api/monitor/consent", JSONObject().put("enabled", true)
        )
        val success = code in 200..299 && response?.optBoolean("ok", false) == true
        Store.putFlag(c, cacheKey, success)
        if (!success) Log.w(TAG, "Server monitor consent check failed: http=$code")
        return success
    }

    /** Bản async dùng cho thao tác phân tích thủ công từ giao diện. */
    private fun ensureServerConsent(c: Context, onReady: (Boolean) -> Unit) {
        if (Store.str(c, "token").isBlank()) {
            onReady(false)
            return
        }
        val cacheKey = serverConsentCacheKey(c)
        if (Store.flag(c, cacheKey)) {
            onReady(true)
            return
        }
        Api.call(c, "POST", "/api/monitor/consent", JSONObject().put("enabled", true)) { code, response ->
            val success = code in 200..299 && response?.optBoolean("ok", false) == true
            Store.putFlag(c, cacheKey, success)
            if (!success) Log.w(TAG, "Server monitor consent check failed: http=$code")
            onReady(success)
        }
    }

    fun isPending(c: Context, targetId: String, conversationKey: String): Boolean =
        Store.flag(c, PENDING_PREFIX + threadId(targetId, conversationKey))

    fun pendingError(c: Context, targetId: String, conversationKey: String): String =
        Store.str(c, ERROR_PREFIX + threadId(targetId, conversationKey))

    /**
     * Xếp lịch bền vững bằng WorkManager. Lịch 15 giây vẫn còn sau khi tiến trình app
     * bị Android thu hồi; tin nhắn mới cùng cuộc trò chuyện được gom vào một transcript.
     */
    fun schedule(c: Context, targetId: String, conversationKey: String) {
        val app = c.applicationContext
        if (!isEnabled(app) || Store.str(app, "token").isBlank()) {
            Log.d(TAG, "Auto AI skipped: disabled or not signed in")
            return
        }
        if (MonitorStore.targets(app).none { it.id == targetId }) {
            Log.w(TAG, "Auto AI skipped: monitored target no longer exists")
            return
        }
        setPending(app, targetId, conversationKey, true)
        val request = buildRequest(
            app, targetId, conversationKey,
            TimeUnit.MILLISECONDS.toSeconds(DEBOUNCE_MS)
        )
        WorkManager.getInstance(app).enqueueUniqueWork(
            uniqueWorkName(targetId, conversationKey),
            ExistingWorkPolicy.KEEP,
            request
        )
        Log.i(TAG, "Auto AI queued: target=$targetId delayMs=$DEBOUNCE_MS")
    }

    private fun enqueueFollowUp(c: Context, targetId: String, conversationKey: String) {
        if (!isEnabled(c) || Store.str(c, "token").isBlank()) return
        setPending(c, targetId, conversationKey, true)
        val request = buildRequest(c, targetId, conversationKey, 0L)
        WorkManager.getInstance(c).enqueueUniqueWork(
            uniqueWorkName(targetId, conversationKey),
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
        Log.i(TAG, "Auto AI follow-up queued: target=$targetId")
    }

    /** Hàng đợi có thể được gọi sau lần gửi thủ công thất bại, nhưng chỉ khi người dùng đã bật tự động. */
    fun queueForRetryIfEnabled(c: Context, targetId: String, conversationKey: String) {
        if (!isEnabled(c) || Store.str(c, "token").isBlank()) return
        if (MonitorStore.targets(c).none { it.id == targetId }) return
        enqueue(c.applicationContext, targetId, conversationKey)
    }

    private fun enqueue(c: Context, targetId: String, conversationKey: String) {
        setPending(c, targetId, conversationKey, true)
        val request = buildRequest(c, targetId, conversationKey, 0L)
        WorkManager.getInstance(c).enqueueUniqueWork(
            uniqueWorkName(targetId, conversationKey),
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    /** Worker gọi lại chính nó sau một khoảng cố định khi backend chưa hoạt động. */
    fun enqueueRetry(c: Context, targetId: String, conversationKey: String) {
        if (!isEnabled(c) || Store.str(c, "token").isBlank()) {
            setPending(c, targetId, conversationKey, false, "Cần bật lại tính năng và đăng nhập để gửi phân tích.")
            return
        }
        if (MonitorStore.targets(c).none { it.id == targetId }) {
            setPending(c, targetId, conversationKey, false)
            return
        }
        val request = buildRequest(c, targetId, conversationKey, RETRY_DELAY_SECONDS)
        WorkManager.getInstance(c).enqueueUniqueWork(
            uniqueWorkName(targetId, conversationKey),
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
    }

    private fun buildRequest(
        c: Context,
        targetId: String,
        conversationKey: String,
        delaySeconds: Long
    ): OneTimeWorkRequest {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        return OneTimeWorkRequestBuilder<ConversationAnalysisWorker>()
            .setInputData(
                workDataOf(
                    ConversationAnalysisWorker.KEY_TARGET_ID to targetId,
                    ConversationAnalysisWorker.KEY_CONVERSATION_KEY to conversationKey
                )
            )
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
            .addTag(WORK_TAG)
            .addTag(targetWorkTag(targetId))
            .apply {
                if (delaySeconds > 0L) setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            }
            .build()
    }

    fun cancelTarget(c: Context, targetId: String) {
        WorkManager.getInstance(c.applicationContext).cancelAllWorkByTag(targetWorkTag(targetId))
        MonitorStore.conversationKeys(c, targetId).forEach { key ->
            setPending(c, targetId, key, false)
        }
    }

    /** Xử lý đồng bộ bên trong Worker; không chặn luồng giao diện. */
    fun processQueued(c: Context, targetId: String, conversationKey: String): QueueResult {
        if (!isEnabled(c) || Store.str(c, "token").isBlank()) {
            setPending(c, targetId, conversationKey, false, "Cần đăng nhập và bật Theo dõi chat để tiếp tục.")
            return QueueResult.DONE
        }
        if (MonitorStore.targets(c).none { it.id == targetId }) {
            setPending(c, targetId, conversationKey, false)
            return QueueResult.DONE
        }

        // Read a wider local window first: outgoing/ambiguous bubbles can be present
        // in the journal, but they must not crowd verified incoming messages out of the
        // 12-message AI transcript.
        val messages = MonitorStore.recentMessages(c, targetId, conversationKey, MESSAGE_LIMIT * 4)
            .filter {
                it.senderRole.equals("OTHER", ignoreCase = true) &&
                    it.senderConfidence >= MIN_INCOMING_SENDER_CONFIDENCE
            }
            .takeLast(MESSAGE_LIMIT)
        if (messages.isEmpty()) {
            setPending(
                c, targetId, conversationKey, false,
                "Không có tin nhắn đến nào được xác định chắc người gửi; tin gửi đi/không rõ người gửi đã bị bỏ qua."
            )
            Log.i(TAG, "AI queue skipped: no confidently incoming messages target=$targetId")
            return QueueResult.DONE
        }

        val id = threadId(targetId, conversationKey)
        val lastTimestamp = messages.last().timestamp
        val lastAnalyzed = Store.str(c, "monitor_ai_last_analyzed_$id").toLongOrNull() ?: 0L
        if (lastTimestamp <= lastAnalyzed) {
            setPending(c, targetId, conversationKey, false)
            return QueueResult.DONE
        }

        val payload = buildPayload(c, targetId, conversationKey, messages)
        if (payload == null) {
            setPending(c, targetId, conversationKey, false, "Không có nội dung phù hợp để phân tích.")
            return QueueResult.DONE
        }

        // Giới hạn tần suất được kiểm tra và ghi nguyên tử trước khi gửi, kể cả khi
        // WorkManager chạy nhiều cuộc trò chuyện gần như cùng lúc.
        val now = System.currentTimeMillis()
        val waitMs = synchronized(this) {
            val lastThreadRequest =
                Store.str(c, "monitor_ai_thread_request_$id").toLongOrNull() ?: 0L
            val lastGlobalRequest =
                Store.str(c, "monitor_ai_global_request").toLongOrNull() ?: 0L
            val remaining = maxOf(
                THREAD_COOLDOWN_MS - (now - lastThreadRequest),
                GLOBAL_COOLDOWN_MS - (now - lastGlobalRequest)
            )
            if (remaining > 0L) {
                remaining
            } else {
                Store.putStr(c, "monitor_ai_thread_request_$id", now.toString())
                Store.putStr(c, "monitor_ai_global_request", now.toString())
                0L
            }
        }
        if (waitMs > 0L) {
            Log.d(TAG, "Auto AI rate limited: retry in ${waitMs}ms target=$targetId")
            return QueueResult.RETRY
        }

        if (!ensureServerConsentBlocking(c)) {
            setPending(c, targetId, conversationKey, true, "Chưa xác nhận được đồng ý phân tích AI trên máy chủ.")
            return QueueResult.RETRY
        }

        Log.i(TAG, "Auto AI sending: target=$targetId messages=${messages.size}")
        val (code, response) = Api.callBlocking(
            c, "POST", "/api/monitor/conversation", payload
        )
        if (code !in 200..299 || response == null) {
            val error = response?.optString("error")?.takeIf { it.isNotBlank() }
                ?: "Chưa kết nối được máy chủ ScamShield."
            val retryable = isRetryable(code) || (code in 200..299 && response == null)
            setPending(c, targetId, conversationKey, retryable, error)
            return if (retryable) QueueResult.RETRY else QueueResult.DONE
        }
        if (!response.has("risk_score") || !response.has("summary")) {
            setPending(c, targetId, conversationKey, true, "Máy chủ chưa trả về kết quả phân tích hợp lệ.")
            return QueueResult.RETRY
        }

        val result = persistResponse(c, targetId, conversationKey, messages, response)
        if (result == null) {
            setPending(c, targetId, conversationKey, true, "Phản hồi phân tích chưa đầy đủ; sẽ thử lại.")
            return QueueResult.RETRY
        }

        Store.putStr(c, "monitor_ai_last_analyzed_$id", result.lastMessageTimestamp.toString())
        setPending(c, targetId, conversationKey, false)

        // Nếu có tin mới đến trong lúc request đang chạy, xếp thêm một lượt thay vì
        // để sự kiện schedule bị bỏ qua bởi unique work đang hoạt động.
        val newestAfterAnalysis = MonitorStore.recentMessages(c, targetId, conversationKey, 1)
            .lastOrNull()?.timestamp ?: 0L
        if (newestAfterAnalysis > result.lastMessageTimestamp) {
            enqueueFollowUp(c, targetId, conversationKey)
        }
        Log.i(TAG, "Auto AI complete: target=$targetId score=${result.riskScore} messages=${result.messageCount}")
        return QueueResult.DONE
    }

    /** Phân tích do người dùng bấm nút; nếu lỗi mạng và đã bật tự động thì xếp hàng gửi lại. */
    fun analyzeNow(
        c: Context,
        targetId: String,
        conversationKey: String,
        onComplete: (ConversationAnalysisResult?, String?) -> Unit
    ) {
        if (Store.str(c, "token").isBlank()) {
            onComplete(null, "Bạn cần đăng nhập ScamShield để dùng trợ lý AI.")
            return
        }

        val messages = MonitorStore.recentMessages(c, targetId, conversationKey, MESSAGE_LIMIT)
        if (messages.isEmpty()) {
            onComplete(null, "Cuộc trò chuyện chưa có nội dung để phân tích.")
            return
        }
        val payload = buildPayload(c, targetId, conversationKey, messages)
        if (payload == null) {
            onComplete(null, "Không có nội dung phù hợp để phân tích.")
            return
        }

        ensureServerConsent(c) { consentReady ->
            if (!consentReady) {
                onComplete(null, "Chưa xác nhận được đồng ý phân tích AI trên máy chủ.")
                return@ensureServerConsent
            }
            Api.call(c, "POST", "/api/monitor/conversation", payload) { code, response ->
            if (code !in 200..299 || response == null) {
                val error = response?.optString("error")?.takeIf { it.isNotBlank() }
                    ?: "AI của ScamShield chưa phân tích được cuộc trò chuyện. Hãy thử lại sau."
                if (isRetryable(code) && isEnabled(c)) {
                    queueForRetryIfEnabled(c, targetId, conversationKey)
                    onComplete(null, "Máy chủ đang tạm thời không phản hồi. Đã lưu yêu cầu trên thiết bị và sẽ tự gửi lại khi máy chủ hoạt động.")
                } else {
                    onComplete(null, error)
                }
                return@call
            }

            val result = persistResponse(c, targetId, conversationKey, messages, response)
            if (result == null) {
                if (isEnabled(c)) {
                    queueForRetryIfEnabled(c, targetId, conversationKey)
                    onComplete(null, "Máy chủ chưa trả kết quả hợp lệ. Yêu cầu đã được xếp hàng để tự thử lại.")
                } else {
                    onComplete(null, "Máy chủ chưa trả về kết quả phân tích hợp lệ.")
                }
                return@call
            }
            val id = threadId(targetId, conversationKey)
            Store.putStr(c, "monitor_ai_last_analyzed_$id", result.lastMessageTimestamp.toString())
            setPending(c, targetId, conversationKey, false)
            onComplete(result, null)
            }
        }
    }

    private fun buildPayload(
        c: Context,
        targetId: String,
        conversationKey: String,
        messages: List<MonitoredMessage>
    ): JSONObject? {
        val payloadMessages = JSONArray()
        messages.forEach { item ->
            val senderRole = item.senderRole.uppercase()
            val senderConfidence = item.senderConfidence.coerceIn(0.0, 1.0)
            if (senderRole != "OTHER" || senderConfidence < MIN_INCOMING_SENDER_CONFIDENCE) {
                return@forEach
            }
            val redactedText = SensitiveDataRedactor.redact(item.body).take(480)
            // URLs in chats have their own VirusTotal path. Remove the raw URL from
            // the conversational transcript so a bare link is not AI text evidence.
            val safeText = if (item.channel == "screen" || item.channel == "social") {
                chatUrlPattern.replace(redactedText, " ").trim()
            } else {
                redactedText
            }
            if (safeText.isNotBlank()) {
                payloadMessages.put(
                    JSONObject()
                        .put("sender", "Người gửi")
                        .put("sender_role", "OTHER")
                        .put("sender_confidence", senderConfidence)
                        .put("source", when (item.channel) {
                            "screen" -> "screen"
                            "sms" -> "sms"
                            else -> "social"
                        })
                        // Accessibility only exposes when a bubble was observed, not when it was sent.
                        .put("timestamp", if (item.channel == "screen") JSONObject.NULL else item.timestamp)
                        .put("observed_at", item.timestamp)
                        .put("text", safeText)
                )
            }
        }
        if (payloadMessages.length() == 0) return null
        val previousMemory = MonitorStore.conversationMemory(c, targetId, conversationKey) ?: JSONObject()
        val safeMemory = SensitiveDataRedactor.redactJsonObject(previousMemory)
        return JSONObject()
            // Server dùng khóa ổn định theo thread; gửi khóa băm để không lộ tên liên hệ/tiêu đề chat.
            .put("conversation_key", "thread-" + threadId(targetId, conversationKey))
            .put("target_id", targetId)
            .put("messages", payloadMessages)
            .put("memory", safeMemory)
    }

    private fun persistResponse(
        c: Context,
        targetId: String,
        conversationKey: String,
        messages: List<MonitoredMessage>,
        response: JSONObject
    ): ConversationAnalysisResult? {
        if (!response.has("risk_score") || !response.has("summary")) return null
        val evidenceJson = response.optJSONArray("evidence") ?: JSONArray()
        val evidence = (0 until evidenceJson.length()).mapNotNull { index ->
            evidenceJson.optString(index).takeIf { it.isNotBlank() }?.let {
                SensitiveDataRedactor.redact(it).take(180)
            }
        }.take(5)
        val score = response.optInt("risk_score", 0).coerceIn(0, 100)
        val level = when {
            score >= 70 -> "HIGH"
            score >= 35 -> "MEDIUM"
            else -> "LOW"
        }
        val result = ConversationAnalysisResult(
            targetId = targetId,
            conversationKey = conversationKey,
            riskScore = score,
            riskLevel = level,
            summary = SensitiveDataRedactor.redact(response.optString("summary")).take(600),
            evidence = evidence,
            recommendedAction = SensitiveDataRedactor.redact(response.optString("recommended_action")).take(500),
            confidence = response.optString("confidence", "LOW").uppercase().take(12),
            analyzedAt = System.currentTimeMillis(),
            messageCount = messages.size,
            lastMessageTimestamp = messages.last().timestamp,
            intent = response.optString("intent", "UNCERTAIN").uppercase().take(24),
            temporalContext = response.optString("temporal_context", "UNKNOWN").uppercase().take(16),
            actor = response.optString("actor", "UNKNOWN").uppercase().take(16),
            target = response.optString("target", "UNKNOWN").uppercase().take(16),
            requestedAction = SensitiveDataRedactor.redact(response.optString("requested_action")).take(240)
        )
        response.optJSONObject("conversation_memory")?.let { memory ->
            MonitorStore.saveConversationMemory(
                c, targetId, conversationKey,
                SensitiveDataRedactor.redactJsonObject(memory),
                result.lastMessageTimestamp
            )
        }
        val previousScore = MonitorStore.saveConversationAnalysis(c, result)
        notifyOnEscalation(c, result, previousScore)
        FloatingSafetyStatus.updateAi(
            c,
            result.riskScore,
            result.summary,
            messages.lastOrNull()?.channel ?: "AI hội thoại"
        )
        return result
    }

    private fun setPending(
        c: Context,
        targetId: String,
        conversationKey: String,
        value: Boolean,
        error: String = ""
    ) {
        val id = threadId(targetId, conversationKey)
        Store.putFlag(c, PENDING_PREFIX + id, value)
        Store.putStr(c, ERROR_PREFIX + id, error.take(300))
    }

    private fun isRetryable(code: Int): Boolean =
        code == -1 || code == 408 || code == 425 || code == 429 || code in 500..599

    private fun uniqueWorkName(targetId: String, conversationKey: String): String =
        "monitor-ai-" + threadId(targetId, conversationKey)

    private fun targetWorkTag(targetId: String): String =
        "monitor-ai-target-" + sha256(targetId).take(24)

    private fun notifyOnEscalation(
        c: Context,
        result: ConversationAnalysisResult,
        previousScore: Int?
    ) {
        val crossedHigh = result.riskScore >= 70 && (previousScore == null || previousScore < 70)
        val crossedMedium = result.riskScore in 35..69 && (previousScore == null || previousScore < 35)
        if (!crossedHigh && !crossedMedium) {
            Log.i(
                TAG,
                "AI analysis stored without a new notification: score=${result.riskScore} " +
                    "previous=${previousScore ?: -1} thresholds=35/70 lastMessage=${result.lastMessageTimestamp}"
            )
            return
        }
        Log.i(
            TAG,
            "AI warning threshold crossed: score=${result.riskScore} previous=${previousScore ?: -1}"
        )

        MonitorStore.markTargetRisk(
            c,
            result.targetId,
            if (crossedHigh) 2 else 1,
            listOf(result.summary) + result.evidence,
            "conversation_ai"
        )

        val title = if (crossedHigh) {
            "🚨 ScamShield AI phát hiện diễn biến chat rủi ro cao"
        } else {
            "⚠️ ScamShield AI phát hiện dấu hiệu đáng ngờ trong chat"
        }
        val details = buildString {
            append(result.summary.ifBlank { "Cuộc trò chuyện có dấu hiệu cần kiểm tra." })
            if (result.evidence.isNotEmpty()) append(" Bằng chứng: ").append(result.evidence.joinToString("; "))
            if (result.recommendedAction.isNotBlank()) append(" Khuyến nghị: ").append(result.recommendedAction)
        }.take(900)
        val spoken = if (crossedHigh) {
            "Cảnh báo ScamShield. AI phát hiện cuộc trò chuyện có mức rủi ro cao. Hãy dừng lại và kiểm chứng trước khi làm theo yêu cầu."
        } else {
            "ScamShield cảnh báo. AI phát hiện dấu hiệu đáng ngờ trong cuộc trò chuyện. Xin bạn hãy cẩn trọng."
        }
        Notifier.show(c, title, details, speechText = spoken)
        Alerter.fire(c, if (crossedHigh) 2 else 1)
        Store.log(c, if (crossedHigh) 2 else 1, title, result.summary)
    }

    private fun threadId(targetId: String, conversationKey: String): String =
        sha256("$targetId|$conversationKey").take(24)

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
