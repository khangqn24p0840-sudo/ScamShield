package vn.scamshield

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A reviewed, sparse feature vector. Raw message text is never needed by this classifier. */
internal data class FeedbackTrainingSample(
    val featureIndices: IntArray,
    val isScam: Boolean
)

/**
 * Small Bernoulli Naive Bayes personalization layer.
 *
 * It is deliberately separate from the bundled TFLite model: TFLite's Interpreter is
 * inference-only in this app. The user feedback updates these local class statistics.
 */
internal object FeedbackNaiveBayes {
    private const val FEATURE_DIM = 4_096
    const val MIN_EXAMPLES_PER_CLASS = 5
    private const val MAX_SCORE_ADJUSTMENT = 8

    fun adjustment(
        samples: List<FeedbackTrainingSample>,
        inputFeatureIndices: IntArray
    ): Int {
        val scamSamples = samples.filter { it.isScam }
        val normalSamples = samples.filterNot { it.isScam }
        if (scamSamples.size < MIN_EXAMPLES_PER_CLASS ||
            normalSamples.size < MIN_EXAMPLES_PER_CLASS
        ) return 0

        val scamDocumentFrequency = IntArray(FEATURE_DIM)
        val normalDocumentFrequency = IntArray(FEATURE_DIM)
        for (sample in scamSamples) {
            sample.featureIndices.distinct().forEach { index ->
                if (index in 0 until FEATURE_DIM) scamDocumentFrequency[index]++
            }
        }
        for (sample in normalSamples) {
            sample.featureIndices.distinct().forEach { index ->
                if (index in 0 until FEATURE_DIM) normalDocumentFrequency[index]++
            }
        }

        val active = inputFeatureIndices.asSequence()
            .filter { it in 0 until FEATURE_DIM }
            .distinct()
            .take(256)
            .toList()
        if (active.isEmpty()) return 0

        // Laplace smoothing prevents a single absent/present token from creating certainty.
        var logOdds = ln(
            (scamSamples.size + 1.0) / (normalSamples.size + 1.0)
        )
        active.forEach { index ->
            val pScam = (scamDocumentFrequency[index] + 1.0) / (scamSamples.size + 2.0)
            val pNormal = (normalDocumentFrequency[index] + 1.0) / (normalSamples.size + 2.0)
            logOdds += ln(pScam / pNormal)
        }

        // Normalize by feature count and cap the final influence so this layer cannot
        // overpower the existing rules or a high-risk rule-based result.
        val normalized = (logOdds / sqrt(active.size.toDouble())).coerceIn(-8.0, 8.0)
        val probability = 1.0 / (1.0 + exp(-normalized))
        return ((probability - 0.5) * 16.0)
            .roundToInt()
            .coerceIn(-MAX_SCORE_ADJUSTMENT, MAX_SCORE_ADJUSTMENT)
    }
}
