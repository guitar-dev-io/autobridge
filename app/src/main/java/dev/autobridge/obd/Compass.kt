package dev.autobridge.obd

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.view.Display
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Compass arithmetic, kept free of Android. The approach follows OBD2 Reader's (MIT). */
object Heading {
    val POINTS = listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")

    /** Degrees in 0 until 360. */
    fun wrap(degrees: Float): Float = ((degrees % 360f) + 360f) % 360f

    /** The nearest of the eight points. */
    fun point(degrees: Float): String = POINTS[(wrap(degrees) / 45f).roundToInt() % 8]

    /** [from] moved a [part] of the way to [to], the shorter way round. */
    fun approach(from: Float, to: Float, part: Float): Float =
        wrap(from + (wrap(to - from + 180f) - 180f) * part)

    /**
     * Which way the car points, from Android's 3 x 3 rotation matrix [r] and the display's
     * [rotation] (Surface.ROTATION_*), or null when the phone's position gives no clear direction.
     *
     * Forward is into the screen when the phone stands in a mount and towards the top of the
     * picture when it lies flat; adding the two covers both and anything between.
     */
    fun facing(r: FloatArray, rotation: Int): Float? {
        val (upX, upY) = when (rotation and 3) {
            1 -> -1f to 0f
            2 -> 0f to -1f
            3 -> 1f to 0f
            else -> 0f to 1f
        }
        val east = r[0] * upX + r[1] * upY - r[2]
        val north = r[3] * upX + r[4] * upY - r[5]
        if (hypot(east, north) < 0.25f) return null
        return wrap(Math.toDegrees(atan2(east, north).toDouble()).toFloat())
    }
}

/**
 * The phone's own compass, shown as the [Gauge.COMPASS] gauge. It needs no adapter and no
 * permission, and runs only while a gauges screen is open. The car's metal can pull it off, and it
 * assumes the phone faces the way the car does, so it is a rough guide. Location is not used: the
 * person has only agreed to that for the features that ask for it.
 */
object PhoneCompass : SensorEventListener {
    private const val SMOOTHING = 0.2f

    private val users = HashSet<Any>()
    private var manager: SensorManager? = null
    private var display: Display? = null
    private val matrix = FloatArray(9)

    /**
     * The display's rotation, asked for again only this often. Asking is a call to another process,
     * and once per sensor event a slow device never got through the events to anything else.
     */
    private const val ROTATION_MS = 250L
    private var rotation = 0
    private var rotationAtMs = 0L

    @Volatile
    private var reading: Reading? = null

    fun isAvailable(context: Context): Boolean = sensor(context) != null

    private fun sensor(context: Context): Sensor? =
        context.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    /** Runs the sensor until every [user] that started it has stopped it. */
    @Synchronized
    fun start(context: Context, user: Any) {
        if (!users.add(user) || manager != null) return
        val app = context.applicationContext
        val sensor = sensor(app) ?: return
        display = app.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        manager = app.getSystemService(SensorManager::class.java)?.also {
            it.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
        }
    }

    @Synchronized
    fun stop(user: Any) {
        if (!users.remove(user) || users.isNotEmpty()) return
        manager?.unregisterListener(this)
        manager = null
        reading = null
    }

    /** [telemetry] with the heading added, so the screens draw it like any other gauge. */
    fun addTo(telemetry: Telemetry): Telemetry =
        reading?.let { Telemetry(telemetry.readings + (Gauge.COMPASS to it)) } ?: telemetry

    override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(matrix, event.values)
        val time = SystemClock.elapsedRealtime()
        if (time - rotationAtMs >= ROTATION_MS) {
            rotation = display?.rotation ?: 0
            rotationAtMs = SystemClock.elapsedRealtime()
        }
        val now = Heading.facing(matrix, rotation) ?: return
        val shown = reading?.let { Heading.approach(it.value, now, SMOOTHING) } ?: now
        reading = Reading(shown, SystemClock.elapsedRealtime())
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
