package dev.autobridge.navigation.route

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.sqrt

/**
 * The phone's gyroscope and accelerometer, as [DeadReckoner] takes them: how fast the car turns
 * about the vertical, and whether it stands still. The phone may be mounted any way up, since the
 * turn is measured about the direction of gravity. Neither sensor needs a permission. A phone
 * without one simply does not report that part.
 */
internal class MotionSensors(context: Context, private val reckoner: DeadReckoner) : SensorEventListener {
    private val manager = context.applicationContext.getSystemService(SensorManager::class.java)
    private val gyroscope = manager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accelerometer = manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    // Gravity, as the slow part of the accelerometer: x, y, z.
    private val up = FloatArray(3)
    private var haveUp = false
    private var shake = 1f
    private var turning = 0f
    private var quietSince: Long? = null

    fun start() {
        // The gyroscope is of no use without knowing which way is up.
        if (accelerometer == null) return
        manager?.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_UI)
        gyroscope?.let { manager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    fun stop() {
        manager?.unregisterListener(this)
        haveUp = false
        quietSince = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values
        val now = SystemClock.elapsedRealtime()
        if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            for (i in 0..2) up[i] = if (haveUp) up[i] + (v[i] - up[i]) * 0.05f else v[i]
            haveUp = true
            val off = sqrt((0..2).map { (v[it] - up[it]) * (v[it] - up[it]) }.sum())
            shake += (off - shake) * 0.1f
            quietSince = if (shake < QUIET_MPS2 && turning < QUIET_DEG) quietSince ?: now else null
            reckoner.onStill(quietSince?.let { now - it >= QUIET_FOR_MS } == true)
        } else if (haveUp) {
            val yaw = clockwise(v, up) ?: return
            turning += (kotlin.math.abs(yaw.toFloat()) - turning) * 0.1f
            reckoner.onYaw(yaw, now)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val QUIET_MPS2 = 0.06f
        private const val QUIET_DEG = 0.5f
        private const val QUIET_FOR_MS = 2_000L

        /** The part of the turn rate [gyro] (rad/s) about the vertical [up], clockwise from above, in degrees per second. */
        internal fun clockwise(gyro: FloatArray, up: FloatArray): Double? {
            val g = sqrt((up[0] * up[0] + up[1] * up[1] + up[2] * up[2]).toDouble())
            if (g < 5) return null
            return -Math.toDegrees((gyro[0] * up[0] + gyro[1] * up[1] + gyro[2] * up[2]) / g)
        }
    }
}
