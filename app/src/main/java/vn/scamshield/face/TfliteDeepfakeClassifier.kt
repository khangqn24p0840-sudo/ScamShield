package vn.scamshield.face

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Bộ phân loại deepfake TFLite đóng gói cùng ứng dụng.
 *
 * deepfake_config.json của mô hình quy định RGB 224x224, chuẩn hóa [-1, 1],
 * thứ tự lớp [Fake, Real] và đầu ra là xác suất Real. Interface của app cần
 * xác suất Fake nên lớp này đổi pFake = 1 - pReal.
 */
class TfliteDeepfakeClassifier(context: Context) : DeepfakeClassifier, AutoCloseable {
    private val interpreter: Interpreter? = try {
        val modelBytes = context.applicationContext.assets.open("deepfake_model.tflite").use { it.readBytes() }
        val modelBuffer = ByteBuffer.allocateDirect(modelBytes.size).order(ByteOrder.nativeOrder())
        modelBuffer.put(modelBytes)
        modelBuffer.rewind()
        Interpreter(modelBuffer, Interpreter.Options().setNumThreads(2))
    } catch (_: Throwable) {
        null
    }

    override val isAvailable: Boolean
        get() = interpreter?.let { model ->
            runCatching {
                val inputShape = model.getInputTensor(0).shape()
                inputShape.size == 4 && inputShape[3] == 3 &&
                    model.getOutputTensor(0).shape().isNotEmpty()
            }.getOrDefault(false)
        } ?: false

    override fun fakeProbability(face: Bitmap): Float? {
        val model = interpreter ?: return null
        return try {
            val inputTensor = model.getInputTensor(0)
            val shape = inputTensor.shape()
            if (shape.size != 4 || shape[3] != 3) return null
            val height = shape[1].takeIf { it > 0 } ?: 224
            val width = shape[2].takeIf { it > 0 } ?: 224
            val scaled = Bitmap.createScaledBitmap(face, width, height, true)
            try {
                val pixels = IntArray(width * height)
                scaled.getPixels(pixels, 0, width, 0, 0, width, height)
                val input = ByteBuffer.allocateDirect(inputTensor.numBytes()).order(ByteOrder.nativeOrder())
                val quant = inputTensor.quantizationParams()
                fun putChannel(channel: Int) {
                    val normalized = channel / 127.5f - 1.0f
                    when (inputTensor.dataType()) {
                        DataType.FLOAT32 -> input.putFloat(normalized)
                        DataType.INT8 -> {
                            val q = if (quant.scale > 0f) {
                                (normalized / quant.scale + quant.zeroPoint).roundToInt()
                            } else (normalized * 127f).roundToInt()
                            input.put(q.coerceIn(-128, 127).toByte())
                        }
                        DataType.UINT8 -> {
                            val q = if (quant.scale > 0f) {
                                (normalized / quant.scale + quant.zeroPoint).roundToInt()
                            } else ((normalized + 1f) * 127.5f).roundToInt()
                            input.put(q.coerceIn(0, 255).toByte())
                        }
                        else -> throw IllegalArgumentException("Kiểu tensor ảnh không được hỗ trợ")
                    }
                }
                for (pixel in pixels) {
                    putChannel((pixel shr 16) and 0xFF)
                    putChannel((pixel shr 8) and 0xFF)
                    putChannel(pixel and 0xFF)
                }
                input.rewind()

                val outputTensor = model.getOutputTensor(0)
                val outputBuffer = ByteBuffer.allocateDirect(outputTensor.numBytes()).order(ByteOrder.nativeOrder())
                model.run(input, outputBuffer)
                outputBuffer.rewind()
                val outputShape = outputTensor.shape()
                val outputCount = outputShape.fold(1) { acc, value -> acc * value.coerceAtLeast(1) }
                if (outputCount < 1) return null
                val values = FloatArray(outputCount)
                val outputQuant = outputTensor.quantizationParams()
                when (outputTensor.dataType()) {
                    DataType.FLOAT32 -> for (i in values.indices) values[i] = outputBuffer.float
                    DataType.INT8 -> for (i in values.indices) {
                        val raw = outputBuffer.get().toInt()
                        values[i] = if (outputQuant.scale > 0f)
                            (raw - outputQuant.zeroPoint) * outputQuant.scale else raw.toFloat()
                    }
                    DataType.UINT8 -> for (i in values.indices) {
                        val raw = outputBuffer.get().toInt() and 0xFF
                        values[i] = if (outputQuant.scale > 0f)
                            (raw - outputQuant.zeroPoint) * outputQuant.scale else raw / 255f
                    }
                    else -> return null
                }

                // Mô hình có [Fake, Real]; tensor 1 phần tử là p(Real) theo config.
                val probabilityReal = (if (values.size >= 2) values[1] else values[0])
                if (!probabilityReal.isFinite()) null
                else (1f - probabilityReal.coerceIn(0f, 1f))
            } finally {
                if (scaled !== face) scaled.recycle()
            }
        } catch (_: Throwable) {
            null
        }
    }

    override fun close() {
        runCatching { interpreter?.close() }
    }
}
