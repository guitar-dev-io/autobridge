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
        val what = words(maneuver, ", ")
        return when {
            inMeters == null -> what
            inMeters < 1000 -> context.getString(R.string.route_say_in_m, inMeters.roundToInt(), what)
            else -> context.getString(R.string.route_say_in_km, "%.1f".format(Locale.US, inMeters / 1000).removeSuffix(".0"), what)
        }
    }

    override fun instruction(maneuver: RouteManeuver): String = words(maneuver, SIGN_BREAK)

    override fun road(maneuver: RouteManeuver): String? = destination(maneuver, SIGN_BREAK)
        ?.let { (toward, names) -> if (toward) context.getString(R.string.route_toward, names) else names }
        ?: maneuver.street

    override fun exitLabel(maneuver: RouteManeuver): String? {
        val number = sign(maneuver)?.number
        return when (maneuver.kind) {
            Maneuver.EXIT_LEFT ->
                if (number == null) context.getString(R.string.route_exit_left)
                else context.getString(R.string.route_exit_left_number, number)
            Maneuver.EXIT_RIGHT ->
                if (number == null) context.getString(R.string.route_exit_right)
                else context.getString(R.string.route_exit_right_number, number)
            else -> number?.let { context.getString(R.string.route_exit_number, it) }
        }
    }

    private fun sign(maneuver: RouteManeuver): ExitSign? =
        maneuver.exitSign?.takeIf { maneuver.kind != Maneuver.ROUNDABOUT && !maneuver.isArrival }

    /**
     * The first two places the sign leads to, or failing those its roads or junction, and whether
     * they are places. A third would make the banner cover the road, or need letters too small to read.
     */
    private fun destination(maneuver: RouteManeuver, between: String): Pair<Boolean, String>? {
        val sign = sign(maneuver) ?: return null
        val names = sign.toward.ifEmpty { sign.branch }.ifEmpty { sign.name }
        if (names.isEmpty()) return null
        return sign.toward.isNotEmpty() to names.take(SIGN_NAMES).joinToString(between)
    }

    private fun words(maneuver: RouteManeuver, between: String): String {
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
                    Maneuver.UTURN, Maneuver.UTURN_LEFT, Maneuver.UTURN_RIGHT -> R.string.route_turn_uturn
                    Maneuver.ROUNDABOUT -> R.string.route_turn_roundabout
                    Maneuver.EXIT -> R.string.route_turn_exit
                    Maneuver.EXIT_LEFT -> R.string.route_turn_exit_left
                    Maneuver.EXIT_RIGHT -> R.string.route_turn_exit_right
                    Maneuver.MERGE -> R.string.route_turn_merge
                    Maneuver.DESTINATION -> R.string.route_turn_arrive
                }
            )
        }
        if (maneuver.isArrival) return text
        val numbered = sign(maneuver)?.number?.let { number ->
            when (maneuver.kind) {
                Maneuver.EXIT, Maneuver.EXIT_LEFT, Maneuver.EXIT_RIGHT -> context.getString(R.string.route_turn_numbered, text, number)
                else -> "$text ${context.getString(R.string.route_exit_number, number)}"
            }
        } ?: text
        val destination = destination(maneuver, between)
        if (destination?.first == true) return context.getString(R.string.route_turn_toward, numbered, destination.second)
        val road = destination?.second ?: maneuver.street ?: return numbered
        return context.getString(R.string.route_turn_onto, numbered, road)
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

    private companion object {
        const val SIGN_BREAK = " / "
        const val SIGN_NAMES = 2
    }
}
