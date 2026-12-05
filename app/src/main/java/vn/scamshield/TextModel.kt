package vn.scamshield

import android.content.Context
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
    private const val LEGACY_ASSET = "scam_text.tflite"
    private const val MERGED_ASSET = "scam_text_merged.tflite"
    private const val MERGED_THRESHOLD_ASSET = "scam_text_merged_threshold.txt"
    private val TOKEN = Regex("[a-z0-9]+")
    private var appCtx: Context? = null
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

        // If the new model is absent or invalid, continue and try the legacy model.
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
        val model = load() ?: return null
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
