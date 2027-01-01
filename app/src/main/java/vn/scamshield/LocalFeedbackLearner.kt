package vn.scamshield

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

data class FeedbackModelStats(
    val scamExamples: Int,
    val normalExamples: Int,
    val pendingExamples: Int
) {
    val isActive: Boolean
        get() = scamExamples + normalExamples > 0
}

/** Hàng chờ phản hồi cho mô hình logistic cá nhân, chạy và lưu hoàn toàn trên thiết bị. */
object LocalFeedbackLearner {
    private const val PREFS = "scamshield_personal_feedback_v1"
    private const val KEY_PENDING = "pending_candidates"
    private const val KEY_EXAMPLES = "reviewed_examples"
    private const val MAX_PENDING = 120
    private const val MAX_EXAMPLES = 500
    private const val PENDING_TTL_MS = 30L * 24 * 60 * 60 * 1000
    private const val MAX_TEXT_CHARS = 2_000
    private const val MAX_FEATURES_PER_SAMPLE = 1_024

    private val lock = Any()

    fun recordCandidate(context: Context, eventId: String, text: String, category: String) {
        val rawText = text.trim().take(MAX_TEXT_CHARS)
        if (eventId.isBlank() || rawText.length < 2) return

        val redactedText = redactSensitiveText(rawText)
        val data = TextModel.prepareTrainingData(rawText, redactedText, MAX_FEATURES_PER_SAMPLE) ?: return
        val signature = signature(data.featureIndices)
        val values = JSONArray()
        data.featureValues.forEach { values.put(it.toDouble()) }

        val record = JSONObject()
            .put("event_id", eventId.take(80))
            .put("signature", signature)
            .put("category", category.take(80))
            .put("model_version", data.modelVersion)
            .put("model_fingerprint", data.modelFingerprint)
            .put("base_logit", data.baseLogit.toDouble())
            .put("features", JSONArray(data.featureIndices.toList()))
            .put("feature_values", values)
            .put("created_at", System.currentTimeMillis())

        synchronized(lock) {
            val prefs = prefs(context)
            val old = readArray(prefs.getString(KEY_PENDING, "[]"))
            val now = System.currentTimeMillis()
            val next = JSONArray()
            for (i in 0 until old.length()) {
                val existing = old.optJSONObject(i) ?: continue
                if (now - existing.optLong("created_at", now) > PENDING_TTL_MS) continue
                if (existing.optString("event_id") == eventId) continue
                next.put(existing)
            }
            next.put(record)
            val bounded = JSONArray()
            val start = (next.length() - MAX_PENDING).coerceAtLeast(0)
            for (i in start until next.length()) bounded.put(next.get(i))
            prefs.edit().putString(KEY_PENDING, bounded.toString()).apply()
        }
    }

    /** "Đúng" = scam; "Không đúng" = benign. Each accepted sample updates weights once. */
    fun applyFeedback(context: Context, eventId: String, isScam: Boolean): String {
        synchronized(lock) {
            val prefs = prefs(context)
            val pending = readArray(prefs.getString(KEY_PENDING, "[]"))
            var candidate: JSONObject? = null
            val keptPending = JSONArray()
            for (i in 0 until pending.length()) {
                val item = pending.optJSONObject(i) ?: continue
                if (item.optString("event_id") == eventId) candidate = item
                else keptPending.put(item)
            }
            val item = candidate
                ?: return "Đã nhận góp ý, nhưng cảnh báo này không còn mẫu văn bản đang chờ."

            fun removePending() {
                prefs.edit().putString(KEY_PENDING, keptPending.toString()).apply()
            }

            val modelVersion = item.optInt("model_version", -1)
            val modelFingerprint = item.optString("model_fingerprint")
            if (modelVersion != TextModel.MODEL_VERSION || modelFingerprint.isBlank() ||
                modelFingerprint != TextModel.currentModelFingerprint()
            ) {
                removePending()
                return "Mẫu cảnh báo thuộc phiên bản cũ nên chưa thể dùng để cập nhật trọng số hiện tại."
            }

            val indexArray = item.optJSONArray("features") ?: JSONArray()
            val valueArray = item.optJSONArray("feature_values")
            if (valueArray == null || valueArray.length() != indexArray.length()) {
                removePending()
                return "Mẫu cũ chưa lưu giá trị đặc trưng nên không thể cập nhật delta_w."
            }

            val indices = ArrayList<Int>(indexArray.length())
            val values = ArrayList<Float>(indexArray.length())
            val seen = HashSet<Int>()
            for (i in 0 until indexArray.length()) {
                val index = indexArray.optInt(i, -1)
                val value = valueArray.optDouble(i, Double.NaN).toFloat()
                if (index in 0 until OnlineLogisticModel.FEATURE_DIM &&
                    seen.add(index) && value.isFinite() && value > 0f && value <= 1f
                ) {
                    indices += index
                    values += value
                }
            }
            if (indices.size < 2) {
                removePending()
                return "Vector đặc trưng không hợp lệ nên chưa cập nhật mô hình."
            }

            val baseLogit = item.optDouble("base_logit", Double.NaN).toFloat()
            if (!baseLogit.isFinite()) {
                removePending()
                return "Mẫu phản hồi thiếu điểm nền hợp lệ nên chưa thể cập nhật mô hình."
            }

            val signature = item.optString("signature")
            val examples = readArray(prefs.getString(KEY_EXAMPLES, "[]"))
            var duplicate = false
            var conflict = false
            for (i in 0 until examples.length()) {
                val existing = examples.optJSONObject(i) ?: continue
                if (!existing.optBoolean("trained", false)) continue
                if (existing.optString("model_fingerprint") != modelFingerprint) continue
                if (existing.optString("signature") == signature) {
                    if (existing.optBoolean("is_scam") == isScam) duplicate = true
                    else conflict = true
                    break
                }
            }
            if (conflict) {
                removePending()
                return "Mẫu này đã có nhãn đã học trái ngược; không cập nhật trùng để tránh làm lệch mô hình."
            }
            if (duplicate) {
                removePending()
                val current = stats(context)
                return "Mẫu này đã được học trước đó. Hiện có ${current.scamExamples} mẫu nghi vấn và ${current.normalExamples} mẫu bình thường."
            }

            val updated = TextModel.learnFromFeedback(
                modelVersion,
                modelFingerprint,
                baseLogit,
                indices.toIntArray(),
                values.toFloatArray(),
                isScam
            )
            if (!updated) {
                // Keep the pending record if persistence failed; do not claim that it was learned.
                return "Chưa lưu được delta_w. Phản hồi vẫn ở hàng chờ; mô hình chưa báo đã học."
            }

            val nextExamples = JSONArray()
            val start = (examples.length() - (MAX_EXAMPLES - 1)).coerceAtLeast(0)
            for (i in start until examples.length()) nextExamples.put(examples.get(i))
            nextExamples.put(
                JSONObject()
                    .put("signature", signature)
                    .put("is_scam", isScam)
                    .put("trained", true)
                    .put("model_version", modelVersion)
                    .put("model_fingerprint", modelFingerprint)
                    .put("created_at", System.currentTimeMillis())
            )
            prefs.edit()
                .putString(KEY_EXAMPLES, nextExamples.toString())
                .putString(KEY_PENDING, keptPending.toString())
                .apply()

            val current = stats(context)
            val label = if (isScam) "nghi vấn" else "bình thường"
            return "Đã cập nhật mô hình logistic trên máy với nhãn $label. Đã học ${current.scamExamples} mẫu nghi vấn và ${current.normalExamples} mẫu bình thường; delta_w/delta_bias đã được lưu."
        }
    }

    /** Counts only samples whose gradient update and delta file save both succeeded. */
    fun stats(context: Context): FeedbackModelStats {
        val prefs = prefs(context)
        val examples = readArray(prefs.getString(KEY_EXAMPLES, "[]"))
        var scam = 0
        var normal = 0
        for (i in 0 until examples.length()) {
            val item = examples.optJSONObject(i) ?: continue
            if (!item.optBoolean("trained", false)) continue
            if (item.optString("model_fingerprint") != TextModel.currentModelFingerprint()) continue
            if (item.optBoolean("is_scam", false)) scam++ else normal++
        }
        val pending = readArray(prefs.getString(KEY_PENDING, "[]")).length()
        return FeedbackModelStats(scam, normal, pending)
    }

    /** Strip direct identifiers/secrets before persisting personal-learning features. */
    internal fun redactSensitiveText(text: String): String {
        var safe = text.take(MAX_TEXT_CHARS)
        safe = safe.replace(Regex("""(?i)\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b"""), " ")
        safe = safe.replace(Regex("""(?i)https?://\S+|www\.\S+"""), " ")
        safe = safe.replace(Regex("""(?<!\w)(?:\+?84|0)?(?:[\s().-]?\d){8,14}(?!\w)"""), " ")
        safe = safe.replace(Regex("""(?<!\d)\d{4,18}(?!\d)"""), " ")
        return safe
    }

    private fun signature(features: IntArray): String {
        val bytes = features.sorted().joinToString(",").toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun readArray(raw: String?): JSONArray =
        runCatching { JSONArray(raw ?: "[]") }.getOrElse { JSONArray() }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
