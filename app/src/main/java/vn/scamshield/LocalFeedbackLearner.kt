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
        get() = scamExamples >= FeedbackNaiveBayes.MIN_EXAMPLES_PER_CLASS &&
            normalExamples >= FeedbackNaiveBayes.MIN_EXAMPLES_PER_CLASS
}

/**
 * Local-only feedback pipeline.
 *
 * Candidate messages are converted immediately to the same 4,096 hashed unigram/bigram
 * buckets used by TextModel. Only sparse bucket indexes are persisted; no raw message,
 * phone number, contact, URL, screenshot or transcript is stored or uploaded.
 */
object LocalFeedbackLearner {
    private const val PREFS = "scamshield_personal_feedback_v1"
    private const val KEY_PENDING = "pending_candidates"
    private const val KEY_EXAMPLES = "reviewed_examples"
    private const val MAX_PENDING = 120
    private const val MAX_EXAMPLES = 500
    private const val PENDING_TTL_MS = 30L * 24 * 60 * 60 * 1000
    private const val MAX_TEXT_CHARS = 2_000

    private val lock = Any()
    @Volatile private var appContext: Context? = null
    @Volatile private var cachedJson: String? = null
    @Volatile private var cachedSamples: List<FeedbackTrainingSample> = emptyList()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** Called when an alert is shown, before the user chooses a feedback action. */
    fun recordCandidate(
        context: Context,
        eventId: String,
        text: String,
        category: String
    ) {
        val safeText = text.trim().take(MAX_TEXT_CHARS)
        if (eventId.isBlank() || safeText.length < 2) return
        val features = sparseFeatures(safeText)
        if (features.size < 2) return
        val signature = signature(features)
        val record = JSONObject()
            .put("event_id", eventId.take(80))
            .put("signature", signature)
            .put("category", category.take(80))
            .put("features", JSONArray(features.toList()))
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
            // Keep newest pending records only.
            val bounded = JSONArray()
            val start = (next.length() - MAX_PENDING).coerceAtLeast(0)
            for (i in start until next.length()) bounded.put(next.get(i))
            prefs.edit().putString(KEY_PENDING, bounded.toString()).apply()
        }
    }

    /**
     * A warning's "Đúng" action is a positive scam example; "Không đúng" is a benign
     * false-positive example. Repeated identical samples are not counted twice. Opposing
     * labels for the same feature signature are rejected rather than silently poisoning data.
     */
    fun applyFeedback(context: Context, eventId: String, isScam: Boolean): String {
        synchronized(lock) {
            val prefs = prefs(context)
            val pending = readArray(prefs.getString(KEY_PENDING, "[]"))
            var candidate: JSONObject? = null
            val keptPending = JSONArray()
            for (i in 0 until pending.length()) {
                val item = pending.optJSONObject(i) ?: continue
                if (item.optString("event_id") == eventId) {
                    candidate = item
                } else {
                    keptPending.put(item)
                }
            }
            prefs.edit().putString(KEY_PENDING, keptPending.toString()).apply()
            val item = candidate ?: return "Đã nhận góp ý. Cảnh báo này không còn mẫu văn bản cục bộ để học."

            val signature = item.optString("signature")
            val featureArray = item.optJSONArray("features") ?: JSONArray()
            val featureIndices = IntArray(featureArray.length()) { featureArray.optInt(it, -1) }
                .filter { it in 0 until 4_096 }
                .distinct()
                .toIntArray()
            if (featureIndices.size < 2) {
                return "Đã nhận góp ý, nhưng không đủ đặc trưng văn bản để cập nhật bộ học."
            }

            val examples = readArray(prefs.getString(KEY_EXAMPLES, "[]"))
            var duplicate = false
            var conflict = false
            for (i in 0 until examples.length()) {
                val existing = examples.optJSONObject(i) ?: continue
                if (existing.optString("signature") == signature) {
                    if (existing.optBoolean("is_scam") == isScam) duplicate = true
                    else conflict = true
                    break
                }
            }

            if (conflict) {
                return "Góp ý đã được nhận nhưng mẫu này có nhãn cũ trái ngược; không nhập trùng để tránh làm sai bộ học."
            }
            if (!duplicate) {
                val next = JSONArray()
                val start = (examples.length() - (MAX_EXAMPLES - 1)).coerceAtLeast(0)
                for (i in start until examples.length()) next.put(examples.get(i))
                next.put(
                    JSONObject()
                        .put("signature", signature)
                        .put("features", JSONArray(featureIndices.toList()))
                        .put("is_scam", isScam)
                        .put("created_at", System.currentTimeMillis())
                )
                prefs.edit().putString(KEY_EXAMPLES, next.toString()).apply()
                cachedJson = null
            }

            val current = stats(context)
            val labelText = if (isScam) "nghi vấn" else "bình thường"
            val duplicateText = if (duplicate) " Mẫu này đã có nên không tính lặp." else " Bộ học cá nhân đã được cập nhật."
            val activeText = if (current.isActive) {
                " Bộ học đã đủ mẫu ở cả hai nhóm và đang điều chỉnh điểm cảnh báo, tối đa ±8 điểm."
            } else {
                " Cần ít nhất 5 mẫu mỗi nhóm để bộ học bắt đầu tác động đến điểm."
            }
            return "Đã ghi nhận mẫu $labelText: ${current.scamExamples} mẫu nghi vấn, ${current.normalExamples} mẫu bình thường.$duplicateText$activeText"
        }
    }

    fun stats(context: Context): FeedbackModelStats {
        val prefs = prefs(context)
        val examples = readArray(prefs.getString(KEY_EXAMPLES, "[]"))
        var scam = 0
        var normal = 0
        for (i in 0 until examples.length()) {
            val item = examples.optJSONObject(i) ?: continue
            if (item.optBoolean("is_scam", false)) scam++ else normal++
        }
        val pending = readArray(prefs.getString(KEY_PENDING, "[]")).length()
        return FeedbackModelStats(scam, normal, pending)
    }

    /** Returns a bounded score adjustment from the local model, or zero before it is ready. */
    fun adjustment(text: String): Int {
        val context = appContext ?: return 0
        if (text.isBlank()) return 0
        val samples = loadSamples(context)
        // Skip feature extraction entirely until both feedback classes have enough examples.
        if (samples.count { it.isScam } < FeedbackNaiveBayes.MIN_EXAMPLES_PER_CLASS ||
            samples.count { !it.isScam } < FeedbackNaiveBayes.MIN_EXAMPLES_PER_CLASS
        ) return 0
        val features = sparseFeatures(text.take(MAX_TEXT_CHARS))
        if (features.isEmpty()) return 0
        return FeedbackNaiveBayes.adjustment(samples, features)
    }

    private fun loadSamples(context: Context): List<FeedbackTrainingSample> {
        val raw = prefs(context).getString(KEY_EXAMPLES, "[]") ?: "[]"
        if (raw == cachedJson) return cachedSamples
        synchronized(lock) {
            if (raw == cachedJson) return cachedSamples
            val array = readArray(raw)
            val parsed = ArrayList<FeedbackTrainingSample>(array.length())
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val features = item.optJSONArray("features") ?: continue
                val indices = IntArray(features.length()) { features.optInt(it, -1) }
                    .filter { it in 0 until 4_096 }
                    .distinct()
                    .toIntArray()
                if (indices.isNotEmpty()) {
                    parsed += FeedbackTrainingSample(indices, item.optBoolean("is_scam", false))
                }
            }
            cachedSamples = parsed
            cachedJson = raw
            return cachedSamples
        }
    }

    /**
     * Remove direct identifiers and secrets before feature extraction. The same redaction
     * is applied to training examples and future predictions so their feature spaces match.
     */
    private fun redactSensitiveText(text: String): String {
        var safe = text.take(MAX_TEXT_CHARS)
        safe = safe.replace(Regex("""(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b"""), " ")
        safe = safe.replace(Regex("""(?i)https?://\\S+|www\\.\\S+"""), " ")
        safe = safe.replace(Regex("""(?<!\\w)(?:\\+?84|0)?(?:[\\s().-]?\\d){8,14}(?!\\w)"""), " ")
        // Long numeric verification codes and account-like sequences are not learning features.
        safe = safe.replace(Regex("""(?<!\\d)\\d{4,18}(?!\\d)"""), " ")
        return safe
    }

    private fun sparseFeatures(text: String): IntArray {
        val safe = redactSensitiveText(text)
        if (safe.isBlank()) return IntArray(0)
        val vector = TextModel.features(safe)
        return vector.indices.asSequence()
            .filter { vector[it] > 0f }
            .take(256)
            .toList()
            .toIntArray()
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
