package dev.autobridge.navigation.route

import dev.autobridge.navigation.Maneuver
import java.io.IOException
import java.net.URI
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Valhalla's `/route` API (https://valhalla.github.io/valhalla/api/turn-by-turn/). Only the
 * maneuver types and numbers are used; the wording is the app's own, so it can be Thai, which
 * Valhalla's narrative does not offer.
 */
class ValhallaRoutingProvider(private val endpoint: String, private val http: HttpClient) : RoutingProvider {
    override val name = "Valhalla"
    override val destinationHost: String? = hostOf(endpoint)

    override suspend fun route(request: RouteRequest): List<Route> {
        if (destinationHost == null) throw RoutingException(RoutingError.NOT_CONFIGURED)
        val (status, body) = try {
            http.send(endpoint.trimEnd('/') + "/route", body(request))
        } catch (error: IOException) {
            throw RoutingException(RoutingError.NETWORK, error.message)
        }
        return when {
            status == 200 -> parse(body)
            status == 429 -> throw RoutingException(RoutingError.RATE_LIMITED)
            status == 400 -> throw RoutingException(RoutingError.NO_ROUTE)
            else -> throw RoutingException(RoutingError.SERVER, "HTTP $status")
        }
    }

    internal fun body(request: RouteRequest): String {
        fun location(p: GeoPoint, type: String) = JSONObject().put("lat", p.lat).put("lon", p.lon).put("type", type)
        val locations = JSONArray()
        val origin = location(request.origin, "break")
        request.headingDeg?.let { origin.put("heading", it) }
        locations.put(origin)
        request.waypoints.forEach { locations.put(location(it, "break")) }
        locations.put(location(request.destination, "break"))

        val auto = JSONObject()
        // 0.5 is Valhalla's "no preference"; 0 asks it to stay off as far as the map allows.
        if (request.avoidTolls) auto.put("use_tolls", 0)
        if (request.avoidHighways) auto.put("use_highways", 0)

        val json = JSONObject()
            .put("locations", locations)
            .put("costing", "auto")
            .put("costing_options", JSONObject().put("auto", auto))
            .put("units", "kilometers")
            .put("directions_type", "maneuvers")
        if (request.waypoints.isEmpty() && request.alternatives > 0) json.put("alternates", request.alternatives)
        return json.toString()
    }

    internal fun parse(body: String): List<Route> {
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
                    street = m.optJSONArray("street_names")?.optString(0)?.takeIf { it.isNotBlank() },
                    roundaboutExit = m.optInt("roundabout_exit_count", 0).takeIf { it > 0 },
                    isArrival = type in 4..6,
                    durationSec = m.optDouble("time", 0.0),
                    distanceM = m.optDouble("length", 0.0) * 1000
                )
            }
        }
        require(points.size >= 2) { "route without a shape" }
        val summary = trip.getJSONObject("summary")
        return Route(points, maneuvers, summary.getDouble("length") * 1000, summary.getDouble("time"), hasToll)
    }

    companion object {
        /** Valhalla's maneuver type numbers in the app's terms. */
        fun maneuver(type: Int): Maneuver = when (type) {
            4, 5, 6 -> Maneuver.DESTINATION
            9 -> Maneuver.SLIGHT_RIGHT
            10 -> Maneuver.TURN_RIGHT
            11 -> Maneuver.SHARP_RIGHT
            12, 13 -> Maneuver.UTURN
            14 -> Maneuver.SHARP_LEFT
            15 -> Maneuver.TURN_LEFT
            16 -> Maneuver.SLIGHT_LEFT
            18, 20 -> Maneuver.EXIT
            19, 21 -> Maneuver.EXIT
            23 -> Maneuver.KEEP_RIGHT
            24 -> Maneuver.KEEP_LEFT
            25, 37, 38 -> Maneuver.MERGE
            26, 27 -> Maneuver.ROUNDABOUT
            else -> Maneuver.STRAIGHT
        }

        /** The host of a usable endpoint, or null. Plain HTTP is only for a server on the LAN. */
        fun hostOf(endpoint: String): String? {
            val uri = runCatching { URI(endpoint.trim()) }.getOrNull() ?: return null
            val host = uri.host ?: return null
            return when (uri.scheme?.lowercase()) {
                "https" -> host
                "http" -> host.takeIf { isLocal(it) }
                else -> null
            }
        }

        private fun isLocal(host: String) = host == "localhost" || host.startsWith("127.") ||
            host.startsWith("10.") || host.startsWith("192.168.") ||
            Regex("172\\.(1[6-9]|2[0-9]|3[01])\\..*").matches(host)
    }
}
