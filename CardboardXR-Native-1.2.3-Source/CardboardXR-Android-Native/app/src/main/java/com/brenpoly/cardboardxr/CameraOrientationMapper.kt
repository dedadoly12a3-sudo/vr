package com.brenpoly.cardboardxr

/** Maps normalized rear-camera sensor-image coordinates into display-normalized coordinates. */
object CameraOrientationMapper {
    fun imageToDisplay(
        x: Float,
        y: Float,
        sensorOrientationDegrees: Int,
        displayRotationQuarterTurns: Int
    ): Pair<Float, Float> {
        val displayDegrees = ((displayRotationQuarterTurns % 4) + 4) % 4 * 90
        val rotation = ((sensorOrientationDegrees - displayDegrees) % 360 + 360) % 360
        return when (rotation) {
            90 -> (1f - y) to x
            180 -> (1f - x) to (1f - y)
            270 -> y to (1f - x)
            else -> x to y
        }
    }
}
