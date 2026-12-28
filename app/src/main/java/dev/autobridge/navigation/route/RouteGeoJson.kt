package dev.autobridge.navigation.route

import org.json.JSONArray
import org.json.JSONObject

/** What the session puts on the map, as the contents of [MapStyle]'s sources. */
internal object RouteGeoJson {
    fun sources(state: SessionState, position: LocationFix?, pin: GeoPoint? = null): Map<String, String> {
        val route = state.route
        val progress = state.progress.takeIf { state.guiding }
        val ahead: List<GeoPoint>
        val done: List<GeoPoint>
        if (route != null && progress != null && !progress.offRoute) {
            val cut = progress.segment.coerceIn(0, route.points.size - 2)
            done = route.points.subList(0, cut + 1) + progress.position
            ahead = listOf(progress.position) + route.points.subList(cut + 1, route.points.size)
        } else {
            done = emptyList()
            ahead = route?.points.orEmpty()
        }
        val markers = JSONArray()
        state.destination?.let { markers.put(marker(it.point, "destination")) }
        // A place picked but not yet routed to.
        pin?.takeIf { state.destination == null }?.let { markers.put(marker(it, "destination")) }
        state.waypoints.forEach { markers.put(marker(it.point, "stop")) }
        if (route != null && state.phase == SessionPhase.PREVIEW) markers.put(marker(route.points.first(), "start"))
        return mapOf(
            MapStyle.ROUTE_SOURCE to lines(listOf(ahead)),
            MapStyle.DONE_SOURCE to lines(listOf(done)),
            MapStyle.ALTERNATE_SOURCE to lines(state.routes.filterIndexed { i, _ -> i != state.selected }.map { it.points }),
            MapStyle.MARKER_SOURCE to collection(markers),
            MapStyle.VEHICLE_SOURCE to vehicle(vehicle(state, position)?.let { at ->
                VehiclePose(at, heading(state, position), state.progress?.takeIf { state.guiding }?.estimated ?: (position?.estimated == true))
            })
        )
    }

    /** The vehicle by itself: [RouteMap] moves it many times a second. */
    fun vehicle(pose: VehiclePose?): String {
        val features = JSONArray()
        if (pose != null) features.put(marker(pose.point, "vehicle").apply {
            getJSONObject("properties").put("estimated", pose.estimated)
            pose.bearingDeg?.let { getJSONObject("properties").put("bearing", it.toDouble()) }
        })
        return collection(features)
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
