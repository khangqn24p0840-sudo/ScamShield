package vn.scamshield

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Cờ thử nghiệm chỉ dành cho nhánh experiment/ai-only-message-alerts.
 * Người dùng phải bật và đồng ý gửi nội dung lên máy chủ trước khi sử dụng.
 */
object AiOnlyExperiment {
    private const val ENABLED_KEY = "ai_only_message_alerts_experiment"
    private const val CONSENT_TOKEN_HASH_KEY = "ai_only_message_alerts_consent_token_hash"
    const val WORK_TAG = "scamshield-ai-only-message"

    private fun currentTokenHash(c: Context): String {
        val token = Store.str(c, "token")
        if (token.isBlank()) return ""
        return MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            .take(24)
    }

    fun isEnabled(c: Context): Boolean {
        if (!Store.flag(c, ENABLED_KEY)) return false
        val current = currentTokenHash(c)
        return current.isNotBlank() && Store.str(c, CONSENT_TOKEN_HASH_KEY) == current
    }

    fun setEnabled(c: Context, enabled: Boolean) {
        val current = currentTokenHash(c)
        if (enabled && current.isBlank()) return
        Store.putFlag(c, ENABLED_KEY, enabled)
        Store.putStr(c, CONSENT_TOKEN_HASH_KEY, if (enabled) current else "")
        ConversationAiMonitor.syncServerConsent(
            c,
            enabled || Store.flag(c, "chat_monitor_gemini_auto")
        )
        if (!enabled) {
            WorkManager.getInstance(c.applicationContext).cancelAllWorkByTag(WORK_TAG)
        }
    }
}

/**
 * Phân tích tin nhắn đơn lẻ bằng endpoint hội thoại hiện có khi không có thread nội bộ.
 * Accessibility / đối tượng được theo dõi tiếp tục dùng ConversationAiMonitor để gửi ngữ cảnh nhiều tin.
 */
class AiOnlyMessageWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        val c = applicationContext
        if (!AiOnlyExperiment.isEnabled(c)) return Result.success()
        if (Store.str(c, "token").isBlank()) {
            Log.w(TAG, "AI-only message skipped: user is signed out")
            return Result.failure()
        }

        val payloadText = inputData.getString(KEY_PAYLOAD).orEmpty()
        if (payloadText.isBlank()) return Result.failure()

        return try {
            if (!ConversationAiMonitor.ensureServerConsentBlocking(c)) {
                Log.w(TAG, "AI-only message blocked: server consent was not confirmed")
                return Result.retry()
            }
            val (code, response) = Api.callBlocking(
                c, "POST", "/api/monitor/conversation", JSONObject(payloadText)
            )
            if (code !in 200..299 || response == null) {
                Log.w(TAG, "AI-only message request failed: http=$code")
                return if (isRetryable(code)) Result.retry() else Result.failure()
            }
            if (!response.has("risk_score") || !response.has("summary")) {
                Log.w(TAG, "AI-only message response is missing risk_score/summary")
                return Result.failure()
            }

            val score = response.optInt("risk_score", 0).coerceIn(0, 100)
            val sourceLabel = inputData.getString(KEY_SOURCE_LABEL).orEmpty()
            val summary = response.optString("summary").take(600)
                .ifBlank { "AI nhận thấy nội dung cần được kiểm tra." }
            FloatingSafetyStatus.updateAi(
                c, score, summary, sourceLabel.ifBlank { "AI tin nhắn" }
            )
            if (score < 35) return Result.success()

            val eventKey = inputData.getString(KEY_EVENT_KEY).orEmpty()
            if (eventKey.isBlank()) return Result.failure()
            val notifiedKey = "ai_only_message_alerted_" + eventKey.take(48)
            if (Store.flag(c, notifiedKey)) return Result.success()
            Store.putFlag(c, notifiedKey, true)

            val high = score >= 70
            val sender = inputData.getString(KEY_SENDER).orEmpty()
            val evidenceJson = response.optJSONArray("evidence") ?: JSONArray()
            val evidence = (0 until evidenceJson.length())
                .mapNotNull { evidenceJson.optString(it).takeIf { item -> item.isNotBlank() } }
                .take(4)
            val title = if (high) {
                "🚨 ScamShield AI cảnh báo tin nhắn rủi ro cao"
            } else {
                "⚠️ ScamShield AI phát hiện tin nhắn đáng ngờ"
            }
            val details = buildString {
                if (sourceLabel.isNotBlank()) append("Nguồn: ").append(sourceLabel).append(". ")
                if (sender.isNotBlank()) append("Người gửi: ").append(sender).append(". ")
                append(summary)
                if (evidence.isNotEmpty()) append(" Bằng chứng: ").append(evidence.joinToString("; "))
                response.optString("recommended_action").takeIf { it.isNotBlank() }?.let {
                    append(" Khuyến nghị: ").append(it.take(350))
                }
            }.take(900)

            val spoken = if (high) {
                "ScamShield AI cảnh báo. Tin nhắn có mức rủi ro cao. Hãy dừng lại và xác minh qua kênh chính thức."
            } else {
                "ScamShield AI phát hiện dấu hiệu đáng ngờ trong tin nhắn. Hãy kiểm tra kỹ trước khi làm theo."
            }
            Notifier.show(c, title, details, speechText = spoken)
            Store.log(c, if (high) 2 else 1, title, details)
            FloatingSafetyStatus.updateAi(c, score, summary, sourceLabel.ifBlank { "AI tin nhắn" })
            Alerter.fire(c, if (high) 2 else 1)
            Log.i(TAG, "AI-only message alert raised: score=$score source=$sourceLabel")
            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "AI-only message worker failed", e)
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "ScamShieldAIOnly"
        private const val KEY_PAYLOAD = "payload_json"
        private const val KEY_EVENT_KEY = "event_key"
        private const val KEY_SOURCE_LABEL = "source_label"
        private const val KEY_SENDER = "sender"

        fun enqueue(
            c: Context,
            source: String,
            conversationKey: String,
            sender: String,
            text: String
        ) {
            if (!AiOnlyExperiment.isEnabled(c) || Store.str(c, "token").isBlank()) return
            val safeText = redactSensitiveText(text).take(3_500)
            if (safeText.isBlank()) return

            val observedAt = System.currentTimeMillis()
            val threadHash = sha256("$source|$conversationKey").take(28)
            val remoteConversationKey = "ai-only-$source-$threadHash"
            val safeSender = redactSensitiveText(sender).take(100)
            val payload = JSONObject()
                .put("conversation_key", remoteConversationKey)
                .put("target_id", remoteConversationKey)
                .put("conversation_title", if (source == "sms") "SMS" else "Tin nhắn chat")
                .put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("sender", safeSender)
                        .put("sender_role", "OTHER")
                        .put("sender_confidence", 1.0)
                        .put("source", source)
                        .put("timestamp", observedAt)
                        .put("text", safeText)
                )
            )
            val eventHash = sha256("$source|$conversationKey|$safeText|$observedAt")
            val request = OneTimeWorkRequestBuilder<AiOnlyMessageWorker>()
                .setInputData(
                    workDataOf(
                        KEY_PAYLOAD to payload.toString(),
                        KEY_EVENT_KEY to eventHash,
                        KEY_SOURCE_LABEL to if (source == "sms") "SMS" else "Thông báo chat",
                        KEY_SENDER to safeSender
                    )
                )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.SECONDS)
                .setInitialDelay(8, TimeUnit.SECONDS)
                .addTag(AiOnlyExperiment.WORK_TAG)
                .build()

            // Keep every SMS event in order so a burst cannot overwrite an earlier
            // message before the server has analyzed it. Social notifications carry a rolling
            // recent-message context, so the newest snapshot may replace a queued older snapshot.
            val policy = if (source == "sms") {
                ExistingWorkPolicy.APPEND_OR_REPLACE
            } else {
                ExistingWorkPolicy.REPLACE
            }
            WorkManager.getInstance(c.applicationContext).enqueueUniqueWork(
                "ai-only-message-$threadHash",
                policy,
                request
            )
        }

        private fun redactSensitiveText(input: String): String {
            var text = input
            text = Regex("(?i)(otp|mã\\s*xác\\s*thực|mã\\s*bảo\\s*mật|verification\\s*code)\\s*[:=\\-]?\\s*\\d{4,8}")
                .replace(text) { match -> match.groupValues[1] + " [đã ẩn]" }
            text = Regex("(?i)(mật\\s*khẩu|password|passcode)\\s*[:=]\\s*[^\\s,;]+")
                .replace(text) { match -> match.groupValues[1] + ": [đã ẩn]" }
            text = text.replace(Regex("(?<!\\d)(?:\\+?84|0)\\d{8,10}(?!\\d)"), "[số điện thoại đã ẩn]")
            text = text.replace(Regex("(?<!\\d)\\d{9,19}(?!\\d)"), "[dãy số đã ẩn]")
            return text
        }

        private fun isRetryable(code: Int): Boolean =
            code == -1 || code == 408 || code == 425 || code == 429 || code in 500..599

        private fun sha256(value: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
