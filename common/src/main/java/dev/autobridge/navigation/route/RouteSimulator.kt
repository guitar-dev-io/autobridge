package dev.autobridge.navigation.route

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Positions of a vehicle driving [route], one per second, at the speed the route expects of each
 * stretch, or at a steady [fixedMps]: gathering speed, and slowing down for the turns. For the
 * auto-drive test mode Android Auto asks navigation apps for; never used for real guidance.
 */
class RouteSimulator(private val route: Route, private val fixedMps: Double? = null) {
    private var traveled = 0.0
    private var segment = 0
    private var stretch = 0
    private var speed = 0.0

    /** The next position, or null once the end has been reported. */
    fun next(timeMs: Long): LocationFix? {
        val total = route.cumulativeM.lastOrNull() ?: return null
        if (route.points.size < 2 || traveled > total) return null
        while (segment < route.points.size - 2 && route.cumulativeM[segment + 1] < traveled) segment++
        val a = route.points[segment]
        val b = route.points[segment + 1]
        val length = route.cumulativeM[segment + 1] - route.cumulativeM[segment]
        val t = if (length > 0) ((traveled - route.cumulativeM[segment]) / length).coerceIn(0.0, 1.0) else 0.0
        val point = GeoPoint(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)
        speed = wanted().coerceIn((speed - BRAKE).coerceAtLeast(MIN_MPS), maxOf(speed, MIN_MPS) + GATHER)
        val fix = LocationFix(point, accuracyM = 5f, bearingDeg = Geo.bearing(a, b).toFloat(),
            speedMps = speed.toFloat(), timeMs = timeMs)
        traveled = if (traveled >= total) total + 1 else minOf(total, traveled + speed)
        return fix
    }

    private fun wanted(): Double {
        val turns = route.maneuvers
        while (stretch < turns.size - 1 && route.cumulativeM[turns[stretch + 1].beginIndex] <= traveled) stretch++
        val here = turns.getOrNull(stretch)
        val usual = here?.takeIf { it.durationSec > 0 && it.distanceM > 0 }?.let { it.distanceM / it.durationSec } ?: USUAL_MPS
        val next = turns.getOrNull(stretch + 1) ?: return fixedMps ?: usual
        // As fast as still allows slowing down to the speed of the turn.
        val left = route.cumulativeM[next.beginIndex] - traveled
        return minOf(fixedMps ?: usual, sqrt(square(turnMps(next.beginIndex)) + 2 * BRAKE * 0.7 * left))
    }

    /** By how sharply the road bends there: a slip road is taken faster than a street corner. */
    private fun turnMps(at: Int): Double {
        if (at <= 0 || at >= route.points.size - 1) return MIN_MPS
        val change = Geo.bearing(route.points[at], route.points[at + 1]) - Geo.bearing(route.points[at - 1], route.points[at])
        val bend = abs((change + 540.0) % 360.0 - 180.0)
        return if (bend < 30) FAST_BEND_MPS else CORNER_MPS
    }

    private fun square(value: Double) = value * value

    private companion object {
        const val USUAL_MPS = 14.0
        const val MIN_MPS = 3.0
        const val CORNER_MPS = 6.0
        const val FAST_BEND_MPS = 22.0
        /** Metres per second gained or lost in a second. */
        const val GATHER = 2.0
        const val BRAKE = 3.0
    }
}
