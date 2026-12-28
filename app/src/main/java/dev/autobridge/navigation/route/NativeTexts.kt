package dev.autobridge.navigation.route

import android.content.Context
import android.content.res.Configuration
import android.text.format.DateFormat
import dev.autobridge.R
import dev.autobridge.common.R as CommonR
import dev.autobridge.i18n.AppLocale
import dev.autobridge.navigation.Maneuver
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** Guidance wording from the app's own strings, so it follows the app language. */
class NativeTexts(private val base: Context, private val wanted: Locale? = null) : NavTexts {
    /** In [wanted] when one is given, for a voice that speaks another language than the screen. */
    private val context: Context
        get() = if (wanted == null) AppLocale.rebase(base)
        else base.createConfigurationContext(Configuration(base.resources.configuration).apply { setLocale(wanted) })

    /** The words for a voice: units in full, since "300 m" is read out letter by letter. */
    fun spoken(maneuver: RouteManeuver, inMeters: Double?): String {
        val what = instruction(maneuver)
        return when {
            inMeters == null -> what
            inMeters < 1000 -> context.getString(R.string.route_say_in_m, inMeters.roundToInt(), what)
            else -> context.getString(R.string.route_say_in_km, "%.1f".format(Locale.US, inMeters / 1000), what)
        }
    }

    override fun instruction(maneuver: RouteManeuver): String {
        val exit = maneuver.roundaboutExit
        val text = if (maneuver.kind == Maneuver.ROUNDABOUT && exit != null) {
            context.getString(R.string.route_turn_roundabout_exit, exit)
        } else {
            context.getString(
                when (maneuver.kind) {
                    Maneuver.STRAIGHT -> R.string.route_turn_straight
                    Maneuver.TURN_LEFT -> R.string.route_turn_left
                    Maneuver.TURN_RIGHT -> R.string.route_turn_right
                    Maneuver.SLIGHT_LEFT -> R.string.route_turn_slight_left
                    Maneuver.SLIGHT_RIGHT -> R.string.route_turn_slight_right
                    Maneuver.SHARP_LEFT -> R.string.route_turn_sharp_left
                    Maneuver.SHARP_RIGHT -> R.string.route_turn_sharp_right
                    Maneuver.KEEP_LEFT -> R.string.route_turn_keep_left
                    Maneuver.KEEP_RIGHT -> R.string.route_turn_keep_right
                    Maneuver.UTURN -> R.string.route_turn_uturn
                    Maneuver.ROUNDABOUT -> R.string.route_turn_roundabout
                    Maneuver.EXIT -> R.string.route_turn_exit
                    Maneuver.MERGE -> R.string.route_turn_merge
                    Maneuver.DESTINATION -> R.string.route_turn_arrive
                }
            )
        }
        val street = maneuver.street
        return if (street == null || maneuver.isArrival) text else context.getString(R.string.route_turn_onto, text, street)
    }

    override fun distance(meters: Double): String =
        if (meters < 1000) "${meters.roundToInt()} ${context.getString(CommonR.string.nav_unit_m)}"
        else String.format(context.resources.configuration.locales[0], "%.1f %s", meters / 1000,
            context.getString(CommonR.string.nav_unit_km))

    override fun duration(seconds: Double): String {
        val minutes = (seconds / 60).roundToInt().coerceAtLeast(1)
        return if (minutes < 60) context.getString(R.string.route_minutes, minutes)
        else context.getString(R.string.route_hours_minutes, minutes / 60, minutes % 60)
    }

    override fun arrivalTime(secondsFromNow: Double): String =
        DateFormat.getTimeFormat(context).format(Date(System.currentTimeMillis() + (secondsFromNow * 1000).toLong()))
}
