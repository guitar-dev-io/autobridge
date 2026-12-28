package dev.autobridge.navigation.route

import org.json.JSONArray
import org.json.JSONObject

/** What the session puts on the map, as the contents of [MapStyle]'s sources. */
internal object RouteGeoJson {
    /** [passed] is where the driven part ends, when that is not yet where [state] has the vehicle. */
    fun sources(state: SessionState, position: LocationFix?, pin: GeoPoint? = null, passed: RouteProgress? = state.progress): Map<String, String> {
        val route = state.route
        val progress = passed.takeIf { state.guiding }
        val points = route?.points.orEmpty()
        val none = ""
        var far: String? = null
        var near = none
        var done = none
        var doneNear = none
        if (route != null && progress != null && !progress.offRoute) {
            val cut = progress.segment.coerceIn(0, points.size - 2)
            val from = cut / STRETCH * STRETCH
            val to = minOf(from + 2 * STRETCH, points.size - 1)
            far = line("from $to", state) { points.subList(to, points.size) }
            near = lines(listOf(listOf(progress.position) + points.subList(cut + 1, to + 1)))
            done = line("until $from", state) { points.subList(0, from + 1) }
            doneNear = lines(listOf(points.subList(from, cut + 1) + progress.position))
        }
        val empty = lines(emptyList())
        return mapOf(
            MapStyle.ROUTE_SOURCE to (far ?: line("all", state) { points }),
            MapStyle.NEAR_SOURCE to near.ifEmpty { empty },
            MapStyle.DONE_SOURCE to done.ifEmpty { empty },
            MapStyle.DONE_NEAR_SOURCE to doneNear.ifEmpty { empty },
            MapStyle.ALTERNATE_SOURCE to kept("others", state) { lines(state.routes.filterIndexed { i, _ -> i != state.selected }.map { it.points }) },
            MapStyle.MARKER_SOURCE to markers(state, pin, vehicle(state, position), heading(state, position))
        )
    }

    /**
     * The same for one still picture, which is written out in full each time: only what lies near
     * [around], or the whole way in [WHOLE_POINTS] points when it is null.
     */
    fun picture(state: SessionState, position: LocationFix?, around: GeoPoint?): Map<String, String> {
        val points = state.route?.points.orEmpty()
        val progress = state.progress.takeIf { state.guiding && it?.offRoute == false && points.size > 1 }
        val cut = progress?.segment?.coerceIn(0, points.size - 2)
        val ahead = if (progress == null || cut == null) points else listOf(progress.position) + points.subList(cut + 1, points.size)
        val done = if (progress == null || cut == null) emptyList() else points.subList(0, cut + 1) + progress.position
        fun trim(line: List<GeoPoint>) = if (around == null) listOf(thin(line)) else near(line, around)
        return mapOf(
            MapStyle.ROUTE_SOURCE to lines(trim(ahead)),
            MapStyle.DONE_SOURCE to lines(trim(done)),
            MapStyle.ALTERNATE_SOURCE to lines(state.routes.filterIndexed { i, _ -> i != state.selected }.flatMap { trim(it.points) }),
            MapStyle.MARKER_SOURCE to markers(state, null, vehicle(state, position), heading(state, position))
        )
    }

    private fun thin(line: List<GeoPoint>): List<GeoPoint> {
        val step = line.size / WHOLE_POINTS + 1
        return if (step == 1) line else line.filterIndexed { i, _ -> i % step == 0 || i == line.lastIndex }
    }

    /** The runs of [line] within [NEAR_M] of [at], each with the point before and after it. */
    private fun near(line: List<GeoPoint>, at: GeoPoint): List<List<GeoPoint>> {
        val runs = mutableListOf<List<GeoPoint>>()
        var start = -1
        for (i in line.indices) {
            val close = Geo.distance(line[i], at) < NEAR_M
            if (close && start < 0) start = maxOf(i - 1, 0)
            if (start >= 0 && (!close || i == line.lastIndex)) {
                runs += line.subList(start, i + 1)
                start = -1
            }
        }
        return runs
    }

    /** Further than the widest picture of the road shows. */
    private const val NEAR_M = 20_000.0
    private const val WHOLE_POINTS = 1_500

    /** Points in a stretch: what is written anew for each position, however long the whole route is. */
    private const val STRETCH = 200

    private var keptRoute: Route? = null
    private var keptRoutes: List<Route>? = null
    private val written = HashMap<String, String>()

    private fun line(part: String, state: SessionState, points: () -> List<GeoPoint>) = kept(part, state) { lines(listOf(points())) }

    /** Writing out a route across the country takes a good part of a second, so it is done once. */
    @Synchronized
    private fun kept(part: String, state: SessionState, write: () -> String): String {
        if (keptRoute !== state.route || keptRoutes !== state.routes || written.size > 8) {
            written.clear()
            keptRoute = state.route
            keptRoutes = state.routes
        }
        return written.getOrPut(part, write)
    }

    /** The marks alone, with the vehicle at [at], which may be between two positions. */
    fun markers(state: SessionState, pin: GeoPoint?, at: GeoPoint?, heading: Float?): String {
        val route = state.route
        val markers = JSONArray()
        state.destination?.let { markers.put(marker(it.point, "destination")) }
        // A place picked but not yet routed to.
        pin?.takeIf { state.destination == null }?.let { markers.put(marker(it, "destination")) }
        state.waypoints.forEach { markers.put(marker(it.point, "stop")) }
        if (route != null && state.phase == SessionPhase.PREVIEW) markers.put(marker(route.points.first(), "start"))
        at?.let {
            val vehicle = marker(it, "vehicle")
            heading?.let { degrees -> vehicle.getJSONObject("properties").put("bearing", degrees.toDouble()) }
            markers.put(vehicle)
        }
        return collection(markers)
    }

    /** Which way the vehicle points; null when standing still off a route, where GPS cannot say. */
    fun heading(state: SessionState, position: LocationFix?): Float? =
        state.progress.takeIf { state.guiding }?.bearingDeg
            ?: position?.bearingDeg?.takeIf { (position.speedMps ?: 0f) >= 1.5f }

    /** Where the vehicle is drawn: on the route while guided, else where GPS says. */
    fun vehicle(state: SessionState, position: LocationFix?): GeoPoint? =
        state.progress.takeIf { state.guiding }?.position ?: position?.point

    private fun lines(all: List<List<GeoPoint>>): String {
        val features = JSONArray()
        for (points in all) {
            if (points.size < 2) continue
            val coordinates = JSONArray()
            points.forEach { coordinates.put(JSONArray().put(it.lon).put(it.lat)) }
            features.put(JSONObject().put("type", "Feature").put("properties", JSONObject())
                .put("geometry", JSONObject().put("type", "LineString").put("coordinates", coordinates)))
        }
        return collection(features)
    }

    private fun marker(point: GeoPoint, kind: String) = JSONObject().put("type", "Feature")
        .put("properties", JSONObject().put("kind", kind))
        .put("geometry", JSONObject().put("type", "Point").put("coordinates", JSONArray().put(point.lon).put(point.lat)))

    private fun collection(features: JSONArray) =
        JSONObject().put("type", "FeatureCollection").put("features", features).toString()
}
