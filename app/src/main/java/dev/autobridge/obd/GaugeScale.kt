package dev.autobridge.obd

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The printed scale of a classic dial: numbers at round steps, one mark between each pair.
 * Works in the unit shown to the driver, so an mph dial counts 0, 20, 40 and not 0, 12, 25.
 */
data class GaugeScale(val ticks: List<Tick>, val thousands: Boolean) {
    data class Tick(val value: Float, val major: Boolean, val text: String)

    companion object {
        private const val MAX_STEPS = 8

        fun of(min: Float, max: Float): GaugeScale {
            val range = (max - min).toDouble()
            if (!range.isFinite() || range <= 0.0) return GaugeScale(emptyList(), false)
            val power = 10.0.pow(floor(log10(range / MAX_STEPS)))
            val step = listOf(1.0, 2.0, 5.0, 10.0).map { it * power }.first { range / it <= MAX_STEPS + 1e-6 }
            val thousands = max >= 3000f && step >= 500.0
            val minor = step / 2.0
            val first = ceil(min / minor - 1e-6).toInt()
            val last = floor(max / minor + 1e-6).toInt()
            val ticks = (first..last).map { i ->
                val value = i * minor
                Tick(value.toFloat(), i % 2 == 0, text(if (thousands) value / 1000.0 else value))
            }
            return GaugeScale(ticks, thousands)
        }

        private fun text(value: Double): String =
            if (abs(value - Math.rint(value)) < 1e-3) Math.rint(value).toLong().toString()
            else String.format(java.util.Locale.US, if (abs(value * 10 - Math.rint(value * 10)) < 1e-3) "%.1f" else "%.2f", value)

        /** How many of [count] blocks are lit; any reading above the bottom of the range lights one. */
        fun lit(fraction: Float?, count: Int): Int = when {
            fraction == null || fraction <= 0f -> 0
            else -> (fraction * count).roundToInt().coerceIn(1, count)
        }
    }
}
