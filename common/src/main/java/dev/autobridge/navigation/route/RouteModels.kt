package dev.autobridge.navigation.route

import dev.autobridge.navigation.Maneuver
import dev.autobridge.navigation.NavLane

/** One instruction of a route. [beginIndex] is the point of [Route.points] where it happens. */
data class RouteManeuver(
    val kind: Maneuver,
    val beginIndex: Int,
    val street: String? = null,
    val roundaboutExit: Int? = null,
    /** True for the arrival at an intermediate stop or at the destination. */
    val isArrival: Boolean = false,
    /** Time from this maneuver to the next one, in seconds. */
    val durationSec: Double = 0.0,
    val distanceM: Double = 0.0,
    /** The lanes leading up to it, left to right; empty when the road data has none. */
    val lanes: List<NavLane> = emptyList(),
    /** What the road sign there says; null when the map has none. */
    val exitSign: ExitSign? = null
)

/** The signposted exit number, places ("toward"), roads and junction name, each in the map's order. */
data class ExitSign(
    val number: String? = null,
    val toward: List<String> = emptyList(),
    val branch: List<String> = emptyList(),
    val name: List<String> = emptyList()
)

enum class RouteSource { ONLINE, OFFLINE }

/** What is being driven, as Valhalla's costing models name it. */
enum class RouteProfile(val costing: String) { CAR("auto"), MOTORCYCLE("motorcycle"), TRUCK("truck") }

/** A calculated route, in the app's own terms: nothing here belongs to one routing engine. */
data class Route(
    val points: List<GeoPoint>,
    val maneuvers: List<RouteManeuver>,
    val distanceM: Double,
    val durationSec: Double,
    val hasToll: Boolean = false,
    /** What calculated it. A trip keeps asking the same one, see [HybridRoutingProvider]. */
    val source: RouteSource = RouteSource.ONLINE,
    /** True when [source] stood in for the one that should have answered. */
    val fallback: Boolean = false
) {
    /** Distance from the start to each point. */
    val cumulativeM: DoubleArray by lazy {
        val out = DoubleArray(points.size)
        for (i in 1 until points.size) out[i] = out[i - 1] + Geo.distance(points[i - 1], points[i])
        out
    }

    /** The segment that [alongM] metres from the start falls in. */
    fun segmentAt(alongM: Double): Int {
        val found = java.util.Arrays.binarySearch(cumulativeM, alongM)
        return (if (found >= 0) found else -found - 2).coerceIn(0, points.size - 2)
    }

    /** The place [alongM] metres from the start. */
    fun at(alongM: Double): GeoPoint {
        val i = segmentAt(alongM)
        val length = cumulativeM[i + 1] - cumulativeM[i]
        val t = if (length > 0) ((alongM - cumulativeM[i]) / length).coerceIn(0.0, 1.0) else 0.0
        val a = points[i]
        val b = points[i + 1]
        return GeoPoint(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)
    }

    /** The way the road runs there, taken over a car's length or two so that bends are round. */
    fun bearingAt(alongM: Double): Double {
        val from = (alongM - BEND_M).coerceAtLeast(0.0)
        val to = (alongM + BEND_M).coerceAtMost(cumulativeM.last())
        val a = at(from)
        val b = at(to)
        if (Geo.distance(a, b) > 1) return Geo.bearing(a, b)
        val i = segmentAt(alongM)
        return Geo.bearing(points[i], points[i + 1])
    }

    private companion object {
        const val BEND_M = 8.0
    }
}

data class RouteRequest(
    val origin: GeoPoint,
    val destination: GeoPoint,
    val waypoints: List<GeoPoint> = emptyList(),
    val avoidTolls: Boolean = false,
    val avoidHighways: Boolean = false,
    /** Extra routes wanted besides the best one. Ignored when there are [waypoints]. */
    val alternatives: Int = 0,
    /** Direction of travel at [origin], so a reroute does not start with a U-turn. */
    val headingDeg: Int? = null,
    val profile: RouteProfile = RouteProfile.CAR,
    /** What calculated the route being replaced; null for a new trip. */
    val keep: RouteSource? = null
)

enum class RoutingError {
    NOT_CONFIGURED, NETWORK, NO_ROUTE, BAD_RESPONSE, RATE_LIMITED, SERVER,
    /** No installed road data covers the trip, and nothing online could answer instead. */
    NO_OFFLINE_DATA,
    /** The installed road data cannot be read. */
    OFFLINE_DAMAGED,
    TIMEOUT
}

class RoutingException(val error: RoutingError, message: String? = null) : Exception(message ?: error.name)

/** A routing engine. Blocking calls; cancel by cancelling the coroutine that makes them. */
interface RoutingProvider {
    val name: String

    /** Where the positions are sent, for the privacy line; null while not set up. */
    val destinationHost: String?

    /** The best route first. */
    suspend fun route(request: RouteRequest): List<Route>

    /**
     * The posted limit in km/h of each segment of [points], a stretch of a route this engine
     * calculated; 0 where unknown. Null when it cannot say.
     */
    suspend fun speedLimits(points: List<GeoPoint>, profile: RouteProfile, source: RouteSource): IntArray? = null
}

/** Places a raw position on a road. */
interface MapMatchingProvider {
    fun match(fix: LocationFix, route: Route, fromIndex: Int): Match

    data class Match(val point: GeoPoint, val segment: Int, val offsetM: Double, val alongM: Double)
}

/** One location reading. [timeMs] is on the elapsed-realtime clock. */
data class LocationFix(
    val point: GeoPoint,
    val accuracyM: Float? = null,
    val bearingDeg: Float? = null,
    val speedMps: Float? = null,
    val timeMs: Long = 0L,
    /** From cell towers and Wi-Fi, not GPS: good enough to show where one is, not to guide by. */
    val coarse: Boolean = false,
    /** Worked out by [DeadReckoner] while GPS was silent, not measured. */
    val estimated: Boolean = false
)
