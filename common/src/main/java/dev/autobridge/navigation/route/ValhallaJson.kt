package dev.autobridge.navigation.route

import dev.autobridge.navigation.Maneuver
import dev.autobridge.navigation.NavLane
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Valhalla's route request and answer (https://valhalla.github.io/valhalla/api/turn-by-turn/), the
 * same for a server and for the engine on the phone. Only the maneuver types and numbers are used;
 * the wording is the app's own, so it can be Thai, which Valhalla's narrative does not offer.
 */
object ValhallaJson {
    fun request(request: RouteRequest): String {
        fun location(p: GeoPoint, type: String) = JSONObject().put("lat", p.lat).put("lon", p.lon).put("type", type)
        val locations = JSONArray()
        val origin = location(request.origin, "break")
        request.headingDeg?.let { origin.put("heading", it) }
        locations.put(origin)
        request.waypoints.forEach { locations.put(location(it, "break")) }
        locations.put(location(request.destination, "break"))

        val costing = request.profile.costing
        val options = JSONObject()
        // 0.5 is Valhalla's "no preference"; 0 asks it to stay off as far as the map allows.
        if (request.avoidTolls) options.put("use_tolls", 0)
        if (request.avoidHighways) options.put("use_highways", 0)

        val json = JSONObject()
            .put("locations", locations)
            .put("costing", costing)
            .put("costing_options", JSONObject().put(costing, options))
            .put("units", "kilometers")
            .put("directions_type", "maneuvers")
            .put("turn_lanes", true)
        if (request.waypoints.isEmpty() && request.alternatives > 0) json.put("alternates", request.alternatives)
        return json.toString()
    }

    fun routes(body: String): List<Route> {
        try {
            val json = JSONObject(body)
            val routes = mutableListOf(trip(json.getJSONObject("trip")))
            val alternates = json.optJSONArray("alternates")
            if (alternates != null) {
                for (i in 0 until alternates.length()) routes += trip(alternates.getJSONObject(i).getJSONObject("trip"))
            }
            return routes
        } catch (error: JSONException) {
            throw RoutingException(RoutingError.BAD_RESPONSE, error.message)
        } catch (error: IllegalArgumentException) {
            throw RoutingException(RoutingError.BAD_RESPONSE, error.message)
        }
    }

    private fun trip(trip: JSONObject): Route {
        val points = ArrayList<GeoPoint>()
        val maneuvers = ArrayList<RouteManeuver>()
        var hasToll = false
        val legs = trip.getJSONArray("legs")
        for (l in 0 until legs.length()) {
            val leg = legs.getJSONObject(l)
            val shape = Geo.decodePolyline(leg.getString("shape"))
            // A later leg starts on the point the one before it ended on.
            val offset = if (points.isEmpty()) 0 else points.size - 1
            points.addAll(if (points.isEmpty()) shape else shape.drop(1))
            val list = leg.getJSONArray("maneuvers")
            for (i in 0 until list.length()) {
                val m = list.getJSONObject(i)
                val type = m.getInt("type")
                // The "start driving" of a later leg is not a turn.
                if (l > 0 && type in 1..3) continue
                if (m.optBoolean("toll")) hasToll = true
                maneuvers += RouteManeuver(
                    kind = maneuver(type),
                    beginIndex = (offset + m.getInt("begin_shape_index")).coerceIn(0, points.size - 1),
                    street = street(m.optJSONArray("street_names")),
                    roundaboutExit = m.optInt("roundabout_exit_count", 0).takeIf { it > 0 },
                    isArrival = type in 4..6,
                    durationSec = m.optDouble("time", 0.0),
                    distanceM = m.optDouble("length", 0.0) * 1000,
                    lanes = lanes(m.optJSONArray("lanes"), leftUturn = type == 13),
                    exitSign = sign(m.optJSONObject("sign"))
                )
            }
        }
        require(points.size >= 2) { "route without a shape" }
        val summary = trip.getJSONObject("summary")
        return Route(points, maneuvers, summary.getDouble("length") * 1000, summary.getDouble("time"), hasToll)
    }

    /** A `trace_attributes` request for the posted limits along [points], which came from a route. */
    fun limitsRequest(points: List<GeoPoint>, profile: RouteProfile): String = JSONObject()
        .put("encoded_polyline", Geo.encodePolyline(points))
        .put("costing", profile.costing)
        .put("shape_match", "walk_or_snap")
        .put("units", "kilometers")
        .put("filters", JSONObject().put("action", "include").put("attributes",
            JSONArray(listOf("edge.speed_limit", "edge.begin_shape_index", "edge.end_shape_index"))))
        .toString()

    /** One limit per segment, 0 where not known; null when the answer is about another shape than the [count] points sent. */
    fun limits(body: String, count: Int): IntArray? = try {
        val edges = JSONObject(body).getJSONArray("edges")
        if (edges.length() == 0 || edges.getJSONObject(edges.length() - 1).getInt("end_shape_index") != count - 1) null
        else IntArray(count - 1).also { out ->
            for (i in 0 until edges.length()) {
                val edge = edges.getJSONObject(i)
                // "unlimited" is a word there, and reads as not known here.
                val limit = edge.optInt("speed_limit", 0).takeIf { it in 5..200 } ?: 0
                for (s in edge.getInt("begin_shape_index").coerceAtLeast(0) until edge.getInt("end_shape_index").coerceAtMost(count - 1)) out[s] = limit
            }
        }
    } catch (error: JSONException) {
        null
    }

    /** The first name that is one: a highway may list its number first, and "3" alone says little on a turn card. */
    private fun street(json: JSONArray?): String? {
        val names = (0 until (json?.length() ?: 0)).map { json!!.optString(it) }.filter { it.isNotBlank() }
        return names.firstOrNull { !ROAD_NUMBER.matches(it) } ?: names.firstOrNull()
    }

    /** "3", "34", "AH2", "E 30", "3344/1". */
    private val ROAD_NUMBER = Regex("[A-Za-z]{0,3}[ .-]?\\d+([/-]\\d+)?")

    /** The words of the road sign at a maneuver: exit number, and where the road leads. */
    private fun sign(json: JSONObject?): ExitSign? {
        if (json == null) return null
        fun texts(key: String): List<String> {
            val list = json.optJSONArray(key)
            return (0 until (list?.length() ?: 0)).mapNotNull { list!!.optJSONObject(it)?.optString("text")?.trim() }
                .filter { it.isNotEmpty() }
        }
        val sign = ExitSign(texts("exit_number_elements").firstOrNull(), texts("exit_toward_elements"),
            texts("exit_branch_elements"), texts("exit_name_elements"))
        return sign.takeIf { it != ExitSign() }
    }

    private fun lanes(json: JSONArray?, leftUturn: Boolean): List<NavLane> {
        if (json == null) return emptyList()
        val lanes = (0 until json.length()).map { i ->
            val lane = json.getJSONObject(i)
            fun sided(mask: Int) = directions(mask).map { if (leftUturn && it == Maneuver.UTURN) Maneuver.UTURN_LEFT else it }
            NavLane(sided(lane.optInt("directions")), sided(lane.optInt("active")).firstOrNull())
        }
        // Without an arrow anywhere, or with none that fits the turn, there is no advice in it.
        return lanes.takeIf { all -> all.any { it.recommended != null } }.orEmpty()
    }

    /** Valhalla's turn lane bits, left to right. */
    private fun directions(mask: Int): List<Maneuver> = LANE_BITS.filter { mask and it.first != 0 }.map { it.second }

    private val LANE_BITS = listOf(
        256 to Maneuver.UTURN, 4 to Maneuver.SHARP_LEFT, 8 to Maneuver.TURN_LEFT, 16 to Maneuver.SLIGHT_LEFT,
        512 to Maneuver.KEEP_LEFT, 2 to Maneuver.STRAIGHT, 1024 to Maneuver.KEEP_RIGHT,
        32 to Maneuver.SLIGHT_RIGHT, 64 to Maneuver.TURN_RIGHT, 128 to Maneuver.SHARP_RIGHT
    )

    /** Valhalla's maneuver type numbers in the app's terms. */
    fun maneuver(type: Int): Maneuver = when (type) {
        4, 5, 6 -> Maneuver.DESTINATION
        9 -> Maneuver.SLIGHT_RIGHT
        10 -> Maneuver.TURN_RIGHT
        11 -> Maneuver.SHARP_RIGHT
        12 -> Maneuver.UTURN_RIGHT
        13 -> Maneuver.UTURN_LEFT
        14 -> Maneuver.SHARP_LEFT
        15 -> Maneuver.TURN_LEFT
        16 -> Maneuver.SLIGHT_LEFT
        18, 20 -> Maneuver.EXIT_RIGHT
        19, 21 -> Maneuver.EXIT_LEFT
        23 -> Maneuver.KEEP_RIGHT
        24 -> Maneuver.KEEP_LEFT
        25, 37, 38 -> Maneuver.MERGE
        26, 27 -> Maneuver.ROUNDABOUT
        else -> Maneuver.STRAIGHT
    }
}
