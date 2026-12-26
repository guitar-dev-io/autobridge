package dev.autobridge.navigation

import java.util.Locale
import kotlin.math.roundToInt

enum class NavUnit { AUTO, METRIC, IMPERIAL }

/** Unit names in the UI language. */
data class NavUnitLabels(val m: String, val km: String, val ft: String, val mi: String, val kmh: String, val mph: String)

object NavFormat {
    private const val METERS_PER_MILE = 1609.344
    private const val METERS_PER_FOOT = 0.3048

    /** AUTO keeps the provider's own text; the others convert from it. */
    fun distance(value: NavDistance, unit: NavUnit, labels: NavUnitLabels, locale: Locale): String = when (unit) {
        NavUnit.AUTO -> value.text
        NavUnit.METRIC ->
            if (value.meters < 1000) "${value.meters.roundToInt()} ${labels.m}"
            else "${decimal(value.meters / 1000, locale)} ${labels.km}"
        NavUnit.IMPERIAL ->
            if (value.meters < METERS_PER_MILE / 10) "${(value.meters / METERS_PER_FOOT).roundToInt()} ${labels.ft}"
            else "${decimal(value.meters / METERS_PER_MILE, locale)} ${labels.mi}"
    }

    private fun decimal(value: Double, locale: Locale) =
        String.format(locale, if (value < 100) "%.1f" else "%.0f", value)

    /** The speed number and its unit, or null when there is no reading. */
    fun speed(kmh: Float?, unit: NavUnit, labels: NavUnitLabels): Pair<String, String>? {
        if (kmh == null || kmh < 0f) return null
        return if (unit == NavUnit.IMPERIAL) "${(kmh / 1.609344f).roundToInt()}" to labels.mph
        else "${kmh.roundToInt()}" to labels.kmh
    }
}
