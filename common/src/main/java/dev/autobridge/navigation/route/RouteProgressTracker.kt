package dev.autobridge.navigation.route

/** Map matching by snapping to the route's own line; no extra request. */
object RouteSnapper : MapMatchingProvider {
    /** Metres a segment that runs another way than the car counts as farther off. */
    private const val WRONG_WAY_M = 30.0
    private const val WRONG_WAY_DEG = 100.0
    private const val HEADING_MPS = 3f

    /** How far ahead of the last match the nearby search looks, in segments. */
    private const val WINDOW = 60

    override fun match(fix: LocationFix, route: Route, fromIndex: Int): MapMatchingProvider.Match {
        // Near the last position first, so a road that passes the same spot twice does not jump.
        val start = (fromIndex - 2).coerceIn(0, route.points.size - 2)
        val near = best(fix, route, start, minOf(route.points.size - 1, start + WINDOW))
        if (near.offsetM <= RouteProgressTracker.OFF_ROUTE_M) return near
        val anywhere = best(fix, route, 0, route.points.size - 1)
        return if (anywhere.offsetM < near.offsetM) anywhere else near
    }

    private fun best(fix: LocationFix, route: Route, from: Int, to: Int): MapMatchingProvider.Match {
        var found: MapMatchingProvider.Match? = null
        var least = 0.0
        // Where a route comes back along itself, or beside itself, the heading tells the two apart.
        val heading = fix.bearingDeg?.toDouble()?.takeIf { (fix.speedMps ?: 0f) >= HEADING_MPS }
        for (i in from until to) {
            val (point, t) = Geo.project(fix.point, route.points[i], route.points[i + 1])
            val offset = Geo.distance(fix.point, point)
            if (found != null && offset >= least) continue
            val against = heading != null && kotlin.math.abs(Geo.turn(heading, Geo.bearing(route.points[i], route.points[i + 1]))) > WRONG_WAY_DEG
            val cost = if (against) offset + WRONG_WAY_M else offset
            if (found == null || cost < least) {
                least = cost
                val along = route.cumulativeM[i] + (route.cumulativeM[i + 1] - route.cumulativeM[i]) * t
                found = MapMatchingProvider.Match(point, i, offset, along)
            }
        }
        return found!!
    }
}

data class RouteProgress(
    val position: GeoPoint,
    val segment: Int,
    val traveledM: Double,
    val remainingM: Double,
    val remainingSec: Double,
    /** The next instruction ahead, and how far it is. */
    val next: RouteManeuver?,
    val distanceToNextM: Double,
    val bearingDeg: Float,
    val offRoute: Boolean,
    val arrived: Boolean,
    /** The instruction after [next], for a "then" line. */
    val then: RouteManeuver? = null,
    /** When and how fast, from the position this is about. */
    val timeMs: Long = 0L,
    val speedMps: Float = 0f,
    /** The position was reckoned, not measured. */
    val estimated: Boolean = false,
    /** The next turn is being approached on a fast road: lanes and words come sooner, see [MapCamera.FAST_MPS]. */
    val fast: Boolean = false
)

/** Turns location fixes into progress along one [route]. Not thread safe. */
class RouteProgressTracker(val route: Route, private val matcher: MapMatchingProvider = RouteSnapper) {
    private var segment = 0
    private var strayed = 0
    /** The turn whose approach was fast; it stays so while the car slows down for it. */
    private var fastTurn: RouteManeuver? = null

    /** Null when the fix is too vague to say anything with. */
    fun update(fix: LocationFix): RouteProgress? {
        val accuracy = fix.accuracyM ?: 0f
        if (accuracy > MAX_ACCURACY_M) return null
        val match = matcher.match(fix, route, segment)
        val limit = maxOf(OFF_ROUTE_M, accuracy * 1.5)
        // One bad reading is GPS noise; several in a row is a different road.
        strayed = if (match.offsetM > limit) strayed + 1 else 0
        val offRoute = strayed >= OFF_ROUTE_FIXES
        val onRoute = match.offsetM <= limit
        if (onRoute) segment = match.segment

        val total = route.cumulativeM.last()
        val along = match.alongM
        val remaining = (total - along).coerceAtLeast(0.0)
        val nextIndex = route.maneuvers.indexOfFirst { route.cumulativeM[it.beginIndex] > along + PASSED_M }
        val next = route.maneuvers.getOrNull(nextIndex) ?: route.maneuvers.lastOrNull()
        val toNext = next?.let { (route.cumulativeM[it.beginIndex] - along).coerceAtLeast(0.0) } ?: remaining

        if ((fix.speedMps ?: 0f) > MapCamera.FAST_MPS && toNext <= FAST_NOTED_M) fastTurn = next
        // The time of what is left of the current stretch, plus every stretch after it.
        val current = if (nextIndex > 0) nextIndex - 1 else if (nextIndex < 0) route.maneuvers.lastIndex else 0
        var seconds = 0.0
        route.maneuvers.getOrNull(current)?.let { m ->
            if (m.distanceM > 0) seconds += m.durationSec * (toNext / m.distanceM).coerceIn(0.0, 1.0)
        }
        for (i in current + 1 until route.maneuvers.size) seconds += route.maneuvers[i].durationSec

        // Arriving ends the trip, so it takes a measured position.
        val arrived = onRoute && !fix.estimated && remaining <= ARRIVE_M && Geo.distance(fix.point, route.points.last()) <= ARRIVE_M * 2
        val heading = fix.bearingDeg?.takeIf { (fix.speedMps ?: 0f) >= MOVING_MPS }
            ?: Geo.bearing(route.points[match.segment], route.points[match.segment + 1]).toFloat()
        return RouteProgress(
            position = if (onRoute) match.point else fix.point,
            segment = segment, traveledM = along, remainingM = remaining, remainingSec = seconds,
            next = next, distanceToNextM = toNext, bearingDeg = heading, offRoute = offRoute, arrived = arrived,
            then = if (nextIndex >= 0) route.maneuvers.getOrNull(nextIndex + 1) else null,
            timeMs = fix.timeMs, speedMps = fix.speedMps ?: 0f, estimated = fix.estimated, fast = next != null && fastTurn === next
        )
    }

    companion object {
        const val OFF_ROUTE_M = 50.0
        const val OFF_ROUTE_FIXES = 3
        const val MAX_ACCURACY_M = 100f
        const val ARRIVE_M = 30.0
        private const val PASSED_M = 8.0
        /** A little beyond where anything changes, so a car braking right there is still counted. */
        private const val FAST_NOTED_M = MapCamera.FAST_M + 500.0
        private const val MOVING_MPS = 1.5f
    }
}
