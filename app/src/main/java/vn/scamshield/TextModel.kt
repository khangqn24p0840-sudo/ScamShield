package vn.scamshield

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Bộ phân loại logistic thuần Kotlin.
 *
 * w và bias gốc được nạp từ asset. Phản hồi cập nhật delta_w/delta_bias trong tệp riêng;
 * không cần TensorFlow Lite Interpreter cho suy luận văn bản.
 * Cách tính đặc trưng PHẢI giống ml/features.py.
 */
object TextModel {
    private const val DIM = OnlineLogisticModel.FEATURE_DIM
    internal const val MODEL_VERSION = 1
    private const val PARAMS_ASSET = "scam_text_params_v1.b64"
    private const val DELTA_FILE = "scam_text_delta_w_v1.bin"
    private const val PARAMS_MAGIC = "SSW1"
    private val TOKEN = Regex("[a-z0-9]+")

    private var appCtx: Context? = null
    private var model: OnlineLogisticModel? = null
    private var modelFingerprint: String? = null
    private var tried = false

    @Volatile
    var status = "chưa nạp"
        private set

    @Synchronized
    fun init(context: Context) {
        appCtx = context.applicationContext
        load()
    }

    @Synchronized
    private fun load(): OnlineLogisticModel? {
        if (tried) return model
        val context = appCtx ?: return null
        tried = true
        try {
            val encoded = context.assets.open(PARAMS_ASSET)
                .bufferedReader(Charsets.US_ASCII)
                .use { it.readText().trim() }
            val payload = Base64.decode(encoded, Base64.DEFAULT)
            if (payload.size != 8 + DIM * 4 + 4) {
                throw IllegalStateException("Sai kích thước asset trọng số")
            }

            val input = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4)
            input.get(magic)
            if (String(magic, Charsets.US_ASCII) != PARAMS_MAGIC || input.int != DIM) {
                throw IllegalStateException("Sai phiên bản hoặc số chiều trọng số")
            }

            val weights = FloatArray(DIM) { input.float }
            val bias = input.float
            val fingerprint = MessageDigest.getInstance("SHA-256")
                .digest(payload.copyOfRange(8, payload.size))
                .joinToString("") { "%02x".format(it) }
            val loadedModel = OnlineLogisticModel(weights, bias, fingerprint)

            val atomicFile = AtomicFile(File(context.filesDir, DELTA_FILE))
            val savedDelta = runCatching { atomicFile.openRead().use { it.readBytes() } }.getOrNull()
            val badDelta = savedDelta != null && !loadedModel.restoreDelta(savedDelta)
            model = loadedModel
            modelFingerprint = fingerprint
            status = if (badDelta) {
                "đã nạp w/bias; tệp delta cũ hoặc lỗi nên đã bỏ qua"
            } else {
                "đã nạp Kotlin logistic: w[4096] + bias + delta_w cá nhân"
            }
        } catch (error: Throwable) {
            model = null
            modelFingerprint = null
            status = "lỗi nạp mô hình Kotlin: ${error.message}"
        }
        return model
    }

    private fun hash(value: String): Int {
        var hash = 0x811C9DC5L
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            hash = hash xor (byte.toLong() and 0xFF)
            hash = (hash * 0x01000193L) and 0xFFFFFFFFL
        }
        return (hash % DIM).toInt()
    }

    /** 4,096 chiều: unigram/bigram FNV-1a, log1p và chuẩn hóa L2. */
    fun features(text: String): FloatArray {
        val words = TOKEN.findAll(ScamDetector.norm(text.take(2_000))).map { it.value }.toList()
        val counts = HashMap<Int, Int>()
        fun add(feature: String) {
            val index = hash(feature)
            counts[index] = (counts[index] ?: 0) + 1
        }
        for (i in words.indices) {
            add("u:" + words[i])
            if (i + 1 < words.size) add("b:" + words[i] + " " + words[i + 1])
        }

        val vector = FloatArray(DIM)
        var squaredSum = 0.0
        for ((index, count) in counts) {
            val value = ln(1.0 + count).toFloat()
            vector[index] = value
            squaredSum += value.toDouble() * value
        }
        val norm = sqrt(squaredSum).toFloat()
        if (norm > 0f) for (index in counts.keys) vector[index] /= norm
        return vector
    }

    internal data class Prediction(
        val baseProbability: Float,
        val personalizedProbability: Float
    )

    /** Base model sees full text in RAM; personal delta uses only a PII-redacted vector. */
    @Synchronized
    internal fun predictDetailed(text: String): Prediction? {
        if (text.isBlank()) return null
        val loaded = load() ?: return null
        return try {
            val baseLogit = loaded.baseLogit(features(text))
            val redacted = LocalFeedbackLearner.redactSensitiveText(text)
            val probabilities = loaded.predictDetailed(baseLogit, features(redacted))
            Prediction(probabilities.base, probabilities.personalized)
        } catch (error: Throwable) {
            status = "lỗi suy luận Kotlin: ${error.message}"
            null
        }
    }

    @Synchronized
    fun predict(text: String): Float? = predictDetailed(text)?.personalizedProbability

    @Synchronized
    internal fun currentModelFingerprint(): String? = modelFingerprint

    /** Creates a sparse redacted training vector; raw text is never persisted. */
    @Synchronized
    internal fun prepareTrainingData(
        rawText: String,
        redactedText: String,
        maxFeatures: Int
    ): TextModelTrainingData? {
        if (rawText.isBlank() || redactedText.isBlank()) return null
        val loaded = load() ?: return null
        val baseLogit = loaded.baseLogit(features(rawText))
        if (!baseLogit.isFinite()) return null

        val vector = features(redactedText)
        val indices = vector.indices.asSequence()
            .filter { vector[it] > 0f }
            .sortedWith(compareByDescending<Int> { vector[it] }.thenBy { it })
            .take(maxFeatures.coerceIn(2, DIM))
            .sorted()
            .toList()
        if (indices.size < 2) return null

        val values = FloatArray(indices.size) { vector[indices[it]] }
        val fingerprint = modelFingerprint ?: return null
        return TextModelTrainingData(MODEL_VERSION, fingerprint, baseLogit, indices.toIntArray(), values)
    }

    /** Applies one online update and persists delta_w/delta_bias with Android AtomicFile. */
    @Synchronized
    internal fun learnFromFeedback(
        modelVersion: Int,
        sampleFingerprint: String,
        baseLogit: Float,
        featureIndices: IntArray,
        featureValues: FloatArray,
        isScam: Boolean
    ): Boolean {
        if (modelVersion != MODEL_VERSION) return false
        val context = appCtx ?: return false
        val loaded = load() ?: return false
        if (sampleFingerprint != modelFingerprint) return false
        val previous = loaded.serializeDelta()
        if (!loaded.train(baseLogit, featureIndices, featureValues, isScam)) return false

        val atomicFile = AtomicFile(File(context.filesDir, DELTA_FILE))
        var stream: FileOutputStream? = null
        val saved = try {
            val output = atomicFile.startWrite()
            stream = output
            output.write(loaded.serializeDelta())
            atomicFile.finishWrite(output)
            stream = null
            true
        } catch (_: Throwable) {
            stream?.let { runCatching { atomicFile.failWrite(it) } }
            false
        }

        if (!saved) {
            loaded.restoreDelta(previous)
            status = "đã nạp mô hình nhưng không lưu được delta_w"
            return false
        }
        status = "đã cập nhật và lưu delta_w/delta_bias bằng Kotlin"
        return true
    }
}
