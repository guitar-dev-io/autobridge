package dev.autobridge.weather

import androidx.annotation.StringRes
import dev.autobridge.R

/** One geocoding match: a place name plus the coordinates a forecast call needs. */
data class WeatherPlace(
    val name: String,
    val admin1: String?,
    val country: String?,
    val latitude: Double,
    val longitude: Double
) {
    /** "Bangkok, Thailand" when both parts exist, otherwise whatever is available. */
    val displayName: String
        get() = listOfNotNull(name, admin1?.takeIf { it != name }, country).distinct().joinToString(", ")
}

/** Current conditions plus today's high/low, resolved for one [WeatherPlace]. */
data class WeatherSnapshot(
    val place: WeatherPlace,
    val temperatureC: Double,
    val feelsLikeC: Double?,
    val windKph: Double,
    val weatherCode: Int,
    val isDay: Boolean,
    val todayHighC: Double?,
    val todayLowC: Double?,
    val fetchedAtMs: Long
) {
    @get:StringRes val conditionRes: Int get() = WeatherCodes.describe(weatherCode)
}

/**
 * WMO weather-interpretation codes as used by Open-Meteo's `weathercode` field. Only the ranges
 * needed for a short one-line condition are mapped; unknown codes fall back to "Weather".
 */
object WeatherCodes {
    @StringRes
    fun describe(code: Int): Int = when (code) {
        0 -> R.string.weather_code_clear
        1, 2, 3 -> R.string.weather_code_partly_cloudy
        45, 48 -> R.string.weather_code_fog
        51, 53, 55 -> R.string.weather_code_drizzle
        56, 57 -> R.string.weather_code_freezing_drizzle
        61, 63, 65 -> R.string.weather_code_rain
        66, 67 -> R.string.weather_code_freezing_rain
        71, 73, 75 -> R.string.weather_code_snow
        77 -> R.string.weather_code_snow_grains
        80, 81, 82 -> R.string.weather_code_showers
        85, 86 -> R.string.weather_code_snow_showers
        95 -> R.string.weather_code_thunderstorm
        96, 99 -> R.string.weather_code_thunderstorm_hail
        else -> R.string.weather_code_other
    }
}
