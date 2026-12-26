package dev.autobridge.navigation.route

/**
 * Positions of a vehicle driving [route] at a steady [speedMps], one per second. For the auto-drive
 * test mode Android Auto asks navigation apps for; never used for real guidance.
 */
class RouteSimulator(private val route: Route, private val speedMps: Double = 14.0) {
    private var traveled = 0.0
    private var segment = 0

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
        traveled = if (traveled >= total) total + 1 else minOf(total, traveled + speedMps)
        return LocationFix(point, accuracyM = 5f, bearingDeg = Geo.bearing(a, b).toFloat(),
            speedMps = speedMps.toFloat(), timeMs = timeMs)
    }
}
