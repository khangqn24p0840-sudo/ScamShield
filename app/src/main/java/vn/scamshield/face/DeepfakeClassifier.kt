package vn.scamshield.face

import android.graphics.Bitmap

/** Abstraction for an on-device deepfake model. */
interface DeepfakeClassifier {
    val isAvailable: Boolean

    /** Returns estimated fake probability (0..1), or null when inference is unavailable. */
    fun fakeProbability(face: Bitmap): Float?

    fun close() {}
}

object NoopClassifier : DeepfakeClassifier {
    override val isAvailable: Boolean = false
    override fun fakeProbability(face: Bitmap): Float? = null
}
