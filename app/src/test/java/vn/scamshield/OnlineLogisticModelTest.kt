package vn.scamshield

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class OnlineLogisticModelTest {
    private val fingerprintA = "a".repeat(64)
    private val fingerprintB = "b".repeat(64)
    private fun features(): Pair<IntArray, FloatArray> =
        intArrayOf(13, 29, 41) to floatArrayOf(0.6f, 0.5f, 0.4f)

    @Test
    fun benignFeedbackLowersProbabilityForTheSameRedactedFeatures() {
        val model = OnlineLogisticModel(FloatArray(OnlineLogisticModel.FEATURE_DIM), 0.4f, fingerprintA)
        val (indices, values) = features()
        val input = FloatArray(OnlineLogisticModel.FEATURE_DIM)
        indices.forEachIndexed { i, index -> input[index] = values[i] }

        val baseLogit = model.baseLogit(input)
        val before = model.predict(baseLogit, input)
        assertTrue(model.train(baseLogit, indices, values, isScam = false))
        val after = model.predict(baseLogit, input)

        assertTrue("Benign label should lower probability: before=$before after=$after", after < before)
        assertTrue(model.deltaWeightAt(indices[0]) < 0f)
        assertTrue(model.deltaBiasValue() < 0f)
    }

    @Test
    fun scamFeedbackRaisesProbabilityForTheSameRedactedFeatures() {
        val model = OnlineLogisticModel(FloatArray(OnlineLogisticModel.FEATURE_DIM), -0.4f, fingerprintA)
        val (indices, values) = features()
        val input = FloatArray(OnlineLogisticModel.FEATURE_DIM)
        indices.forEachIndexed { i, index -> input[index] = values[i] }

        val baseLogit = model.baseLogit(input)
        val before = model.predict(baseLogit, input)
        assertTrue(model.train(baseLogit, indices, values, isScam = true))
        val after = model.predict(baseLogit, input)

        assertTrue("Scam label should raise probability: before=$before after=$after", after > before)
        assertTrue(model.deltaWeightAt(indices[0]) > 0f)
        assertTrue(model.deltaBiasValue() > 0f)
    }

    @Test
    fun savedDeltaRestoresTheSamePrediction() {
        val first = OnlineLogisticModel(FloatArray(OnlineLogisticModel.FEATURE_DIM), 0.1f, fingerprintA)
        val (indices, values) = features()
        val input = FloatArray(OnlineLogisticModel.FEATURE_DIM)
        indices.forEachIndexed { i, index -> input[index] = values[i] }
        val baseLogit = first.baseLogit(input)
        repeat(3) { first.train(baseLogit, indices, values, isScam = true) }
        val expected = first.predict(baseLogit, input)

        val second = OnlineLogisticModel(FloatArray(OnlineLogisticModel.FEATURE_DIM), 0.1f, fingerprintA)
        assertTrue(second.restoreDelta(first.serializeDelta()))
        assertEquals(expected, second.predict(baseLogit, input), 1e-6f)
    }

    @Test
    fun baseProbabilityIsNotChangedByPersonalFeedback() {
        val model = OnlineLogisticModel(FloatArray(OnlineLogisticModel.FEATURE_DIM), -0.3f, fingerprintA)
        val (indices, values) = features()
        val input = FloatArray(OnlineLogisticModel.FEATURE_DIM)
        indices.forEachIndexed { i, index -> input[index] = values[i] }

        val baseLogit = model.baseLogit(input)
        val before = model.predictDetailed(baseLogit, input)
        assertTrue(model.train(baseLogit, indices, values, isScam = true))
        val after = model.predictDetailed(baseLogit, input)

        assertEquals(before.base, after.base, 0f)
        assertTrue(after.personalized > after.base)
    }

    @Test
    fun deltaFromDifferentBaseModelIsRejected() {
        val first = OnlineLogisticModel(FloatArray(OnlineLogisticModel.FEATURE_DIM), 0.1f, fingerprintA)
        val (indices, values) = features()
        assertTrue(first.train(0.1f, indices, values, isScam = true))

        val newerBase = OnlineLogisticModel(FloatArray(OnlineLogisticModel.FEATURE_DIM), 0.1f, fingerprintB)
        assertFalse(newerBase.restoreDelta(first.serializeDelta()))
        assertEquals(0f, newerBase.deltaBiasValue(), 0f)
    }

    @Test
    fun corruptedDeltaIsRejected() {
        val model = OnlineLogisticModel(FloatArray(OnlineLogisticModel.FEATURE_DIM), 0f, fingerprintA)
        assertFalse(model.restoreDelta(byteArrayOf(1, 2, 3)))
        val snapshot = model.serializeDelta()
        snapshot[0] = 0
        assertFalse(model.restoreDelta(snapshot))
        assertEquals(0f, model.deltaBiasValue(), 0f)
        assertTrue(abs(model.deltaWeightAt(500)) < 1e-7f)
    }
}
