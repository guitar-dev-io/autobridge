package dev.autobridge.navigation.route

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** How much of a trip the installed road data covers. */
enum class Coverage { NONE, PARTIAL, FULL }

/** The routing engine on the phone. The app backs it with Valhalla Mobile. */
interface OfflineEngine {
    suspend fun coverage(points: List<GeoPoint>): Coverage

    /** Valhalla's `route`. Off the main thread; throws [RoutingException]. */
    suspend fun route(points: List<GeoPoint>, request: String): String

    /** Valhalla's `trace_attributes`. */
    suspend fun trace(points: List<GeoPoint>, request: String): String
}

/** Finds the road under the last few positions. */
interface RoadMatcher {
    /** The newest of [trace] moved onto its road, or null when it cannot tell. */
    suspend fun match(trace: List<LocationFix>, profile: RouteProfile): LocationFix?
}

/** Routes calculated on the phone, with the same requests and answers as a Valhalla server. */
class OfflineRoutingProvider(private val engine: OfflineEngine, private val timeoutMs: Long = 20_000L) : RoutingProvider, RoadMatcher {
    override val name = "Valhalla (offline)"
    override val destinationHost: String? = null

    suspend fun coverage(request: RouteRequest): Coverage = engine.coverage(request.stops())

    override suspend fun route(request: RouteRequest): List<Route> {
        if (coverage(request) == Coverage.NONE) throw RoutingException(RoutingError.NO_OFFLINE_DATA)
        val answer = try {
            // The native call itself cannot be interrupted: this stops waiting for it.
            withTimeout(timeoutMs) { engine.route(request.stops(), ValhallaJson.request(request)) }
        } catch (error: TimeoutCancellationException) {
            throw RoutingException(RoutingError.TIMEOUT)
        }
        return ValhallaJson.routes(answer).map { it.copy(source = RouteSource.OFFLINE) }
    }

    override suspend fun speedLimits(points: List<GeoPoint>, profile: RouteProfile, source: RouteSource): IntArray? {
        if (points.size < 2 || engine.coverage(listOf(points.first(), points.last())) != Coverage.FULL) return null
        return try {
            val answer = withTimeout(timeoutMs) {
                engine.trace(listOf(points.first(), points.last()), ValhallaJson.limitsRequest(points, profile))
            }
            ValhallaJson.limits(answer, points.size)
        } catch (error: TimeoutCancellationException) {
            null
        } catch (error: RoutingException) {
            null
        }
    }

    override suspend fun match(trace: List<LocationFix>, profile: RouteProfile): LocationFix? {
        val last = trace.lastOrNull() ?: return null
        if (trace.size < 2 || engine.coverage(trace.map { it.point }) != Coverage.FULL) return null
        val shape = JSONArray()
        trace.forEach { shape.put(JSONObject().put("lat", it.point.lat).put("lon", it.point.lon).put("time", it.timeMs / 1000)) }
        val request = JSONObject().put("shape", shape).put("costing", profile.costing).put("shape_match", "map_snap")
            .put("filters", JSONObject().put("action", "include")
                .put("attributes", JSONArray(listOf("matched.point", "matched.type", "matched.distance_from_trace_point"))))
        return try {
            val points = JSONObject(withTimeout(MATCH_MS) { engine.trace(trace.map { it.point }, request.toString()) })
                .getJSONArray("matched_points")
            val at = points.getJSONObject(points.length() - 1)
            if (at.optString("type") == "unmatched") return null
            val point = GeoPoint(at.getDouble("lat"), at.getDouble("lon"))
            last.copy(point = point).takeIf { Geo.distance(point, last.point) <= MAX_MOVE_M }
        } catch (error: TimeoutCancellationException) {
            null
        } catch (error: RoutingException) {
            null
        } catch (error: JSONException) {
            null
        }
    }

    private companion object {
        const val MATCH_MS = 1_500L
        /** A match farther away than this is another road, not GPS noise. */
        const val MAX_MOVE_M = 40.0
    }
}

internal fun RouteRequest.stops() = listOf(origin) + waypoints + destination
