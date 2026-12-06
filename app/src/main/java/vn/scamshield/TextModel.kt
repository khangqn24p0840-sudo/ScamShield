package vn.scamshield

import android.content.Context
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Mô hình TFLite trả xác suất giống mẫu lừa đảo (0..1).
 * Ưu tiên scam_text_merged.tflite; nếu thiếu hoặc lỗi thì dùng scam_text.tflite.
 * Ngưỡng mô hình gộp được đọc từ scam_text_merged_threshold.txt.
 * Cách tính đặc trưng PHẢI giống ml/features.py.
 */
object TextModel {
    private const val DIM = 4096
    private const val STAGE1_ASSET = "scam_stage1_logreg_int8.bin"
    private const val LEGACY_ASSET = "scam_text.tflite"
    private const val MERGED_ASSET = "scam_text_merged.tflite"
    private const val MERGED_THRESHOLD_ASSET = "scam_text_merged_threshold.txt"
    private val TOKEN = Regex("[a-z0-9]+")
    private var appCtx: Context? = null
    private data class LinearModel(
        val labels: List<String>,
        val weights: Array<FloatArray>,
        val bias: FloatArray,
        val scamIndex: Int
    )

    @Volatile private var linearModel: LinearModel? = null
    private var interp: Interpreter? = null
    private var tried = false

    /** Ngưỡng quyết định do validation chọn; mặc định giữ ngưỡng cũ 0.5. */
    @Volatile var threshold: Float = 0.5f
        private set

    /** Trạng thái để kiểm tra khi gỡ lỗi: "chưa nạp" | "đã nạp" | "lỗi: ..." */
    @Volatile var status = "chưa nạp"
        private set

    fun init(c: Context) { appCtx = c.applicationContext }

    @Synchronized private fun load(): Interpreter? {
        if (tried) return interp
        val c = appCtx ?: return null
        tried = true
        var lastError: Throwable? = null

        // Prefer the trained Stage-1 LogisticRegression preview model.
        // It uses the same hashed features and needs no TensorFlow runtime.
        try {
            val bytes = c.assets.open(STAGE1_ASSET).use { it.readBytes() }
            val loaded = readLinearModel(bytes)
            if (loaded != null) {
                linearModel = loaded
                threshold = 0.5f
                status = "đã nạp " + STAGE1_ASSET + " (Stage 1; ngưỡng 50%)"
                return null
            }
        } catch (e: Throwable) {
            lastError = e
        }

        // If the preview asset is absent or invalid, fall back to existing TFLite assets.
        for (asset in listOf(MERGED_ASSET, LEGACY_ASSET)) {
            val bytes = try {
                c.assets.open(asset).use { it.readBytes() }
            } catch (e: Throwable) {
                lastError = e
                continue
            }

            try {
                val buffer = ByteBuffer.allocateDirect(bytes.size)
                    .order(ByteOrder.nativeOrder())
                buffer.put(bytes)
                buffer.rewind()
                val loaded = Interpreter(buffer, Interpreter.Options().setNumThreads(1))

                val loadedThreshold = if (asset == MERGED_ASSET) {
                    try {
                        c.assets.open(MERGED_THRESHOLD_ASSET).bufferedReader().use {
                            it.readText().trim().toFloat()
                        }
                    } catch (_: Throwable) {
                        0.5f
                    }
                } else {
                    0.5f
                }.let { value ->
                    if (value.isFinite() && value >= 0f && value < 1f) value else 0.5f
                }

                interp = loaded
                threshold = loadedThreshold
                status = "đã nạp " + asset + " (ngưỡng " +
                    (threshold * 100).toInt() + "%)"
                return interp
            } catch (e: Throwable) {
                lastError = e
            }
        }

        interp = null
        threshold = 0.5f
        status = "lỗi: " + (lastError?.message ?: "không tìm thấy tệp mô hình")
        return null
    }

    /** Đọc mô hình SSQ2: mỗi lớp có thang int8 riêng để giảm sai số lượng tử hóa. */
    private fun readLinearModel(bytes: ByteArray): LinearModel? {
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(input.remaining() >= 16) { "Tệp mô hình quá ngắn" }
        val magic = ByteArray(4)
        input.get(magic)
        require(String(magic, Charsets.US_ASCII) == "SSQ2") { "Sai định dạng mô hình" }
        val version = input.int
        val dimension = input.int
        val classCount = input.int
        require(version == 1 && dimension == DIM && classCount in 2..8) { "Header mô hình không hợp lệ" }
        val labels = ArrayList<String>(classCount)
        repeat(classCount) {
            require(input.remaining() >= 2) { "Thiếu nhãn lớp" }
            val length = input.short.toInt() and 0xFFFF
            require(length in 1..64 && input.remaining() >= length) { "Nhãn lớp không hợp lệ" }
            val raw = ByteArray(length)
            input.get(raw)
            labels += String(raw, Charsets.UTF_8)
        }
        val expected = classCount * (4 + DIM) + classCount * 4
        require(input.remaining() == expected) { "Kích thước trọng số không hợp lệ" }
        val weights = Array(classCount) {
            val scale = input.float
            require(scale.isFinite() && scale > 0f) { "Thang lượng tử hóa không hợp lệ" }
            FloatArray(DIM) { input.get().toInt().toFloat() * scale }
        }
        val bias = FloatArray(classCount) { input.float }
        require(bias.all { it.isFinite() }) { "Bias mô hình không hợp lệ" }
        val scamIndex = labels.indexOf("scam")
        if (scamIndex < 0) return null
        return LinearModel(labels, weights, bias, scamIndex)
    }

    private fun predictLinear(text: String, model: LinearModel): Float {
        val x = features(text)
        val logits = FloatArray(model.labels.size)
        for (classIndex in model.labels.indices) {
            var sum = model.bias[classIndex]
            val row = model.weights[classIndex]
            for (i in 0 until DIM) sum += row[i] * x[i]
            logits[classIndex] = sum
        }
        val maxLogit = logits.maxOrNull() ?: return 0f
        val expScores = DoubleArray(logits.size)
        var denominator = 0.0
        for (i in logits.indices) {
            val value = exp((logits[i] - maxLogit).toDouble())
            expScores[i] = value
            denominator += value
        }
        if (!denominator.isFinite() || denominator <= 0.0) return 0f
        return (expScores[model.scamIndex] / denominator).toFloat().coerceIn(0f, 1f)
    }

    private fun hash(s: String): Int {
        var h = 0x811C9DC5L
        for (b in s.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toLong() and 0xFF)
            h = (h * 0x01000193L) and 0xFFFFFFFFL
        }
        return (h % DIM).toInt()
    }

    fun features(text: String): FloatArray {
        val words = TOKEN.findAll(ScamDetector.norm(text.take(2000)))
            .map { it.value }.toList()
        val counts = HashMap<Int, Int>()
        fun add(feature: String) {
            val index = hash(feature)
            counts[index] = (counts[index] ?: 0) + 1
        }
        for (i in words.indices) {
            add("u:" + words[i])
            if (i + 1 < words.size) add("b:" + words[i] + " " + words[i + 1])
        }
        val x = FloatArray(DIM)
        var ss = 0.0
        for ((index, count) in counts) {
            val value = ln(1.0 + count).toFloat()
            x[index] = value
            ss += value.toDouble() * value
        }
        val n = sqrt(ss).toFloat()
        if (n > 0f) for (index in counts.keys) x[index] /= n
        return x
    }

    /** Xác suất lừa đảo 0..1, hoặc null nếu chưa có mô hình / lỗi. */
    @Synchronized fun predict(text: String): Float? {
        if (text.isBlank()) return null
        load()
        val linear = linearModel
        if (linear != null) {
            return try {
                predictLinear(text, linear)
            } catch (e: Throwable) {
                status = "lỗi: " + e.message
                null
            }
        }
        val model = interp ?: return null
        return try {
            val output = Array(1) { FloatArray(1) }
            model.run(arrayOf(features(text)), output)
            val probability = output[0][0]
            if (probability.isFinite()) probability.coerceIn(0f, 1f) else null
        } catch (e: Throwable) {
            status = "lỗi: " + e.message
            null
        }
    }
}
