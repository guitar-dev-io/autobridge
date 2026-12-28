package dev.autobridge.navigation.route

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The limits signed along a route, in km/h, as far as the map data has them. */
class SpeedLimits(private val stretches: List<Stretch>) {
    data class Stretch(val fromM: Double, val toM: Double, val kmh: Int)

    val isEmpty get() = stretches.isEmpty()

    /** The limit [alongM] metres from the start, or null where the map has none. */
    fun at(alongM: Double): Int? = stretches.firstOrNull { alongM >= it.fromM && alongM < it.toM }?.kmh

    companion object {
        /** Public servers refuse longer traces. */
        const val LONGEST_M = 200_000.0

        /** Valhalla's `trace_attributes` over the route it has just calculated. */
        fun request(route: Route, profile: RouteProfile): String = JSONObject()
            .put("encoded_polyline", Geo.encodePolyline(route.points))
            .put("costing", profile.costing)
            .put("shape_match", "walk_or_snap")
            .put("units", "kilometers")
            .put("filters", JSONObject().put("action", "include").put("attributes", JSONArray(
                listOf("edge.speed_limit", "edge.begin_shape_index", "edge.end_shape_index", "shape")
            )))
            .toString()

        /** Null when the answer is not about this [route]. */
        fun parse(body: String, route: Route): SpeedLimits? = try {
            val json = JSONObject(body)
            val shape = Geo.decodePolyline(json.getString("shape"))
            val along = DoubleArray(shape.size)
            for (i in 1 until shape.size) along[i] = along[i - 1] + Geo.distance(shape[i - 1], shape[i])
            val total = route.cumulativeM.last()
            if (shape.size < 2 || kotlin.math.abs(along.last() - total) > maxOf(50.0, total * 0.02)) null else {
                val edges = json.getJSONArray("edges")
                SpeedLimits((0 until edges.length()).mapNotNull { i ->
                    val edge = edges.getJSONObject(i)
                    // Absent or 0: not in the map. Above 200: "unlimited", or a mistake.
                    val kmh = edge.optInt("speed_limit", 0).takeIf { it in 5..200 } ?: return@mapNotNull null
                    val from = edge.getInt("begin_shape_index").coerceIn(shape.indices)
                    val to = edge.getInt("end_shape_index").coerceIn(shape.indices)
                    Stretch(along[from], along[to], kmh)
                })
            }
        } catch (error: JSONException) {
            null
        } catch (error: IllegalArgumentException) {
            null
        }
    }
}
