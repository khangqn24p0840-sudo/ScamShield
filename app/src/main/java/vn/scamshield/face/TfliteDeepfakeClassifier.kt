package vn.scamshield.face

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * TFLite adapter for the repository's ScamShield Deepfake model.
 * Model contract (deepfake_config.json): 224x224 RGB, float input normalized to [-1, 1],
 * output is probability_of_real; class order for a two-value output is [Fake, Real].
 */
class TfliteDeepfakeClassifier(
    context: Context,
    assetName: String = "deepfake.tflite"
) : DeepfakeClassifier {

    private val interpreter: Interpreter? = try {
        val modelBytes = context.applicationContext.assets.open(assetName).use { it.readBytes() }
        val modelBuffer = ByteBuffer.allocateDirect(modelBytes.size)
            .order(ByteOrder.nativeOrder())
            .apply { put(modelBytes); rewind() }
        Interpreter(modelBuffer, Interpreter.Options().setNumThreads(2))
    } catch (_: Exception) {
        null
    }

    override val isAvailable: Boolean
        get() = interpreter != null

    @Synchronized
    override fun fakeProbability(face: Bitmap): Float? {
        val tflite = interpreter ?: return null
        return try {
            val inputShape = tflite.getInputTensor(0).shape()
            if (inputShape.size != 4 || inputShape[1] != 224 ||
                inputShape[2] != 224 || inputShape[3] != 3
            ) return null

            val scaled = Bitmap.createScaledBitmap(face, 224, 224, true)
            try {
                val input = ByteBuffer.allocateDirect(4 * 224 * 224 * 3)
                    .order(ByteOrder.nativeOrder())
                val pixels = IntArray(224 * 224)
                scaled.getPixels(pixels, 0, 224, 0, 0, 224, 224)
                for (pixel in pixels) {
                    input.putFloat((((pixel shr 16) and 0xFF) / 127.5f) - 1f)
                    input.putFloat((((pixel shr 8) and 0xFF) / 127.5f) - 1f)
                    input.putFloat(((pixel and 0xFF) / 127.5f) - 1f)
                }
                input.rewind()

                val outputShape = tflite.getOutputTensor(0).shape()
                val outputSize = outputShape.lastOrNull() ?: return null
                if (outputSize !in 1..2) return null
                val output = Array(1) { FloatArray(outputSize) }
                tflite.run(input, output)

                // The model returns P(Real), so invert it for the analyzer's P(Fake) contract.
                val probabilityReal = if (outputSize == 1) output[0][0] else output[0][1]
                if (!probabilityReal.isFinite()) null
                else (1f - probabilityReal).coerceIn(0f, 1f)
            } finally {
                if (scaled !== face) scaled.recycle()
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun close() {
        interpreter?.close()
    }
}
