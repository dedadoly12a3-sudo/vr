package com.brenpoly.cardboardxr

/** Original camera pinch rule: hand must be seen in 3 results; close below 0.40, release above 0.80. */
class PinchGate(
    private val closeRatio: Float = 0.40f,
    private val releaseRatio: Float = 0.80f,
    private val steadyResults: Int = 2
) {
    var isPinched: Boolean = false
        private set
    private var seenFrames = 0

    fun update(ratio: Float?, presence: Float = 1f): Boolean {
        if (ratio == null || !ratio.isFinite() || presence < 0.5f) {
            reset()
            return false
        }
        seenFrames++
        if (!isPinched && ratio < closeRatio && seenFrames > steadyResults) {
            isPinched = true
        } else if (isPinched && ratio > releaseRatio) {
            isPinched = false
        }
        return isPinched
    }

    fun reset() {
        isPinched = false
        seenFrames = 0
    }
}
