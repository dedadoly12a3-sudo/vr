package com.brenpoly.cardboardxr

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import kotlin.math.abs

/** Short-range 3DoF orientation reference for the CameraX fallback (not a substitute for ARCore SLAM). */
class FallbackHeadTracker(
    context: Context,
    private val onOrientationDelta: (yawDegrees: Float, pitchDegrees: Float) -> Unit
) : SensorEventListener {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor = manager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        ?: manager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val rotation = FloatArray(9)
    private val remapped = FloatArray(9)
    private val orientation = FloatArray(3)
    private var referenceYaw: Float? = null
    private var referencePitch: Float? = null
    var displayRotation: Int = Surface.ROTATION_0

    fun start() {
        referenceYaw = null
        referencePitch = null
        sensor?.let { manager?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    fun stop() { manager?.unregisterListener(this) }

    override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rotation, event.values)
        when (displayRotation) {
            Surface.ROTATION_90 -> SensorManager.remapCoordinateSystem(rotation, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, remapped)
            Surface.ROTATION_180 -> SensorManager.remapCoordinateSystem(rotation, SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y, remapped)
            Surface.ROTATION_270 -> SensorManager.remapCoordinateSystem(rotation, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, remapped)
            else -> System.arraycopy(rotation, 0, remapped, 0, 9)
        }
        SensorManager.getOrientation(remapped, orientation)
        val yaw = Math.toDegrees(orientation[0].toDouble()).toFloat()
        val pitch = Math.toDegrees(orientation[1].toDouble()).toFloat()
        if (referenceYaw == null || referencePitch == null) {
            referenceYaw = yaw
            referencePitch = pitch
            onOrientationDelta(0f, 0f)
            return
        }
        val yawDelta = shortestAngle(yaw - (referenceYaw ?: yaw)).coerceIn(-65f, 65f)
        val pitchDelta = (pitch - (referencePitch ?: pitch)).coerceIn(-45f, 45f)
        if (abs(yawDelta) <= 65f && abs(pitchDelta) <= 45f) onOrientationDelta(yawDelta, pitchDelta)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun shortestAngle(value: Float): Float = ((value + 540f) % 360f) - 180f
}
