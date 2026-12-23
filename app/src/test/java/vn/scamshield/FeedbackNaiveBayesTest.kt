package vn.scamshield

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackNaiveBayesTest {
    private fun examples(): List<FeedbackTrainingSample> = buildList {
        repeat(6) { add(FeedbackTrainingSample(intArrayOf(10, 11, 12), true)) }
        repeat(6) { add(FeedbackTrainingSample(intArrayOf(20, 21, 22), false)) }
    }

    @Test
    fun waitsForBothFeedbackClassesBeforeInfluencingScores() {
        val samples = listOf(
            FeedbackTrainingSample(intArrayOf(10, 11), true),
            FeedbackTrainingSample(intArrayOf(10, 11), true),
            FeedbackTrainingSample(intArrayOf(20, 21), false),
            FeedbackTrainingSample(intArrayOf(20, 21), false)
        )
        assertEquals(0, FeedbackNaiveBayes.adjustment(samples, intArrayOf(10, 11)))
    }

    @Test
    fun confirmedScamFeaturesIncreaseRiskAndBenignFeaturesDecreaseIt() {
        val samples = examples()
        val scamDelta = FeedbackNaiveBayes.adjustment(samples, intArrayOf(10, 11, 12))
        val benignDelta = FeedbackNaiveBayes.adjustment(samples, intArrayOf(20, 21, 22))
        assertTrue("Expected scam features to increase risk, got $scamDelta", scamDelta > 0)
        assertTrue("Expected benign features to reduce risk, got $benignDelta", benignDelta < 0)
        assertTrue(kotlin.math.abs(scamDelta) <= 8)
        assertTrue(kotlin.math.abs(benignDelta) <= 8)
    }
}
