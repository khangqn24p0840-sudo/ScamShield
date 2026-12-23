package vn.scamshield

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp

/** Logistic regression thuần Kotlin với trọng số nền bất biến và delta cá nhân. */
internal data class TextModelTrainingData(
    val modelVersion: Int,
    val modelFingerprint: String,
    val baseLogit: Float,
    val featureIndices: IntArray,
    val featureValues: FloatArray
)

internal class OnlineLogisticModel(
    baseWeights: FloatArray,
    private val baseBias: Float,
    private val baseFingerprint: String
) {
    companion object {
        const val FEATURE_DIM = 4_096
        private const val DELTA_MAGIC = 0x324C4453 // "SDL2" in little-endian
        private const val LEARNING_RATE = 0.08f
        private const val EPOCHS_PER_FEEDBACK = 4
        private const val L2 = 0.001f
        private const val BIAS_LEARNING_SCALE = 0.20f
        private const val MAX_DELTA_WEIGHT = 0.35f
        private const val MAX_DELTA_BIAS = 0.25f
        private const val MAX_PERSONAL_LOGIT = 2.0f
    }

    private val baseWeights = baseWeights.copyOf()
    private val deltaWeights = FloatArray(FEATURE_DIM)
    private var deltaBias = 0f

    init {
        require(this.baseWeights.size == FEATURE_DIM) { "Expected $FEATURE_DIM base weights" }
        require(this.baseWeights.all { it.isFinite() }) { "Base weights contain non-finite values" }
        require(baseBias.isFinite()) { "Base bias is not finite" }
        require(baseFingerprint.matches(Regex("[0-9a-f]{64}"))) { "Base fingerprint must be SHA-256 hex" }
    }

    @Synchronized
    fun baseLogit(features: FloatArray): Float {
        require(features.size == FEATURE_DIM) { "Feature vector must have $FEATURE_DIM values" }
        var result = baseBias
        for (i in 0 until FEATURE_DIM) {
            val value = features[i]
            if (value != 0f) result += baseWeights[i] * value
        }
        return result
    }

    /** Base model sees the full message; personal deltas see only the redacted vector. */
    internal data class Probabilities(
        val base: Float,
        val personalized: Float
    )

    @Synchronized
    fun predictDetailed(baseLogit: Float, redactedFeatures: FloatArray): Probabilities {
        require(redactedFeatures.size == FEATURE_DIM) { "Feature vector must have $FEATURE_DIM values" }
        var personalLogit = deltaBias
        for (i in 0 until FEATURE_DIM) {
            val value = redactedFeatures[i]
            if (value != 0f) personalLogit += deltaWeights[i] * value
        }
        val boundedPersonalLogit = personalLogit.coerceIn(-MAX_PERSONAL_LOGIT, MAX_PERSONAL_LOGIT)
        return Probabilities(
            base = sigmoid(baseLogit.coerceIn(-40f, 40f)),
            personalized = sigmoid((baseLogit + boundedPersonalLogit).coerceIn(-40f, 40f))
        )
    }

    @Synchronized
    fun predict(baseLogit: Float, redactedFeatures: FloatArray): Float =
        predictDetailed(baseLogit, redactedFeatures).personalized

    /** A feedback label performs conservative online SGD steps over binary cross-entropy. */
    @Synchronized
    fun train(
        baseLogit: Float,
        featureIndices: IntArray,
        featureValues: FloatArray,
        isScam: Boolean
    ): Boolean {
        if (!baseLogit.isFinite() || featureIndices.isEmpty() ||
            featureIndices.size != featureValues.size
        ) return false

        val seen = BooleanArray(FEATURE_DIM)
        for (i in featureIndices.indices) {
            val index = featureIndices[i]
            val value = featureValues[i]
            if (index !in 0 until FEATURE_DIM || seen[index] ||
                !value.isFinite() || value <= 0f || value > 1f
            ) return false
            seen[index] = true
        }

        val target = if (isScam) 1f else 0f
        repeat(EPOCHS_PER_FEEDBACK) {
            var personalLogit = deltaBias
            for (i in featureIndices.indices) {
                personalLogit += deltaWeights[featureIndices[i]] * featureValues[i]
            }
            val boundedLogit = (baseLogit + personalLogit.coerceIn(
                -MAX_PERSONAL_LOGIT,
                MAX_PERSONAL_LOGIT
            )).coerceIn(-40f, 40f)
            val error = target - sigmoid(boundedLogit)

            for (i in featureIndices.indices) {
                val index = featureIndices[i]
                val oldDelta = deltaWeights[index]
                val gradient = error * featureValues[i] - L2 * oldDelta
                deltaWeights[index] = (oldDelta + LEARNING_RATE * gradient)
                    .coerceIn(-MAX_DELTA_WEIGHT, MAX_DELTA_WEIGHT)
            }
            deltaBias = (deltaBias + LEARNING_RATE * BIAS_LEARNING_SCALE * error)
                .coerceIn(-MAX_DELTA_BIAS, MAX_DELTA_BIAS)
        }
        return true
    }

    /** Compact versioned file: header + non-zero (index, delta) pairs only. */
    @Synchronized
    fun serializeDelta(): ByteArray {
        var count = 0
        for (value in deltaWeights) if (abs(value) > 1e-8f) count++
        val fingerprintBytes = baseFingerprint.toByteArray(Charsets.US_ASCII)
        val out = ByteBuffer.allocate(80 + count * 8).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(DELTA_MAGIC)
        out.putInt(FEATURE_DIM)
        out.put(fingerprintBytes)
        out.putFloat(deltaBias)
        out.putInt(count)
        for (i in deltaWeights.indices) {
            val value = deltaWeights[i]
            if (abs(value) > 1e-8f) {
                out.putInt(i)
                out.putFloat(value)
            }
        }
        return out.array()
    }

    /** Rejects corrupt, unsupported, non-finite or out-of-range persisted data. */
    @Synchronized
    fun restoreDelta(payload: ByteArray): Boolean {
        if (payload.size < 80) return false
        return try {
            val input = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
            if (input.int != DELTA_MAGIC || input.int != FEATURE_DIM) return false
            val fingerprintBytes = ByteArray(64)
            input.get(fingerprintBytes)
            if (String(fingerprintBytes, Charsets.US_ASCII) != baseFingerprint) return false
            val restoredBias = input.float
            val count = input.int
            if (!restoredBias.isFinite() || abs(restoredBias) > MAX_DELTA_BIAS ||
                count !in 0..FEATURE_DIM || input.remaining() != count * 8
            ) return false

            val restored = FloatArray(FEATURE_DIM)
            val seen = BooleanArray(FEATURE_DIM)
            repeat(count) {
                val index = input.int
                val value = input.float
                if (index !in 0 until FEATURE_DIM || seen[index] ||
                    !value.isFinite() || abs(value) > MAX_DELTA_WEIGHT
                ) return false
                seen[index] = true
                restored[index] = value
            }
            restored.copyInto(deltaWeights)
            deltaBias = restoredBias
            true
        } catch (_: Throwable) {
            false
        }
    }

    internal fun deltaWeightAt(index: Int): Float =
        if (index in 0 until FEATURE_DIM) deltaWeights[index] else 0f

    internal fun deltaBiasValue(): Float = deltaBias

    private fun sigmoid(value: Float): Float =
        if (value >= 0f) {
            1f / (1f + exp(-value))
        } else {
            val e = exp(value)
            e / (1f + e)
        }
}
