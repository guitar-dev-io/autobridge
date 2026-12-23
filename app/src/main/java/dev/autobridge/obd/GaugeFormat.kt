package dev.autobridge.obd

import kotlin.math.roundToInt

/**
 * How a gauge value is written for the person looking at it. Values are stored in the unit the
 * profile gives them; the conversion to imperial goes by that unit (°C to °F, km/h to mph), so a
 * gauge a profile adds is converted without being known by name.
 */
object GaugeFormat {
    private const val CELSIUS = "°C"
    private const val KMH = "km/h"
    private val ONE_DECIMAL = setOf("V", "psi", "g/s", "L/h")
    private const val LAMBDA = "λ"
    private const val KM = "km"

    private fun baseUnit(gauge: Gauge): String = GaugeCatalog.info(gauge)?.unit.orEmpty()

    fun convert(gauge: Gauge, value: Float, imperial: Boolean): Float = when {
        !imperial -> value
        baseUnit(gauge) == CELSIUS -> value * 9f / 5f + 32f
        baseUnit(gauge) == KMH || baseUnit(gauge) == KM -> value * 0.621371f
        else -> value
    }

    fun unit(gauge: Gauge, imperial: Boolean): String {
        val unit = baseUnit(gauge)
        return when {
            imperial && unit == CELSIUS -> "°F"
            imperial && unit == KMH -> "mph"
            imperial && unit == KM -> "mi"
            else -> unit
        }
    }

    fun text(gauge: Gauge, value: Float, imperial: Boolean): String {
        // 359.6 rounds to 360, which is written 0.
        if (gauge == Gauge.COMPASS) return "${Heading.point(value)} ${value.roundToInt() % 360}"
        val shown = convert(gauge, value, imperial)
        return when (baseUnit(gauge)) {
            in ONE_DECIMAL -> String.format(java.util.Locale.US, "%.1f", shown)
            LAMBDA -> String.format(java.util.Locale.US, "%.2f", shown)
            else -> shown.roundToInt().toString()
        }
    }
}
