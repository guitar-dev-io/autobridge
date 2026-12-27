package dev.autobridge.navigation.route

/** Which of the offered routes a tap on the map means. */
object RoutePick {
    /** The index of the route closest to [tap], or null when none passes within [toleranceM]. */
    fun nearest(routes: List<Route>, tap: GeoPoint, toleranceM: Double): Int? =
        routes.indices.map { index ->
            val points = routes[index].points
            index to (0 until points.size - 1).minOf { Geo.distance(tap, Geo.project(tap, points[it], points[it + 1]).first) }
        }.filter { it.second <= toleranceM }.minByOrNull { it.second }?.first

    /** A point on [route] to hang its label on, clear of the other routes where they differ. */
    fun labelPoint(route: Route, others: List<Route>): GeoPoint {
        val shared = others.flatMapTo(HashSet()) { it.points }
        val own = route.points.filterNot { it in shared }
        return (own.ifEmpty { route.points })[own.ifEmpty { route.points }.size / 2]
    }
}
