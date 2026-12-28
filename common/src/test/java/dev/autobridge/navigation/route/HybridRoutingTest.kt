package dev.autobridge.navigation.route

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val A = GeoPoint(13.70, 100.50)
private val B = GeoPoint(13.71, 100.50)

private fun straight() = Route(listOf(A, B), listOf(
    RouteManeuver(dev.autobridge.navigation.Maneuver.STRAIGHT, 0, durationSec = 60.0, distanceM = 1112.0),
    RouteManeuver(dev.autobridge.navigation.Maneuver.DESTINATION, 1, isArrival = true)), 1112.0, 60.0)

private class Server(var error: RoutingError? = null, override val destinationHost: String? = "route.example") : RoutingProvider {
    override val name = "server"
    val asked = mutableListOf<RouteRequest>()
    override suspend fun route(request: RouteRequest): List<Route> {
        asked += request
        error?.let { throw RoutingException(it) }
        return listOf(straight())
    }
}

private class Phone(var coverage: Coverage, var error: RoutingError? = null) : OfflineEngine {
    var routes = 0
    var traceAnswer: String? = null
    var hang = false
    override suspend fun coverage(points: List<GeoPoint>) = coverage
    override suspend fun route(points: List<GeoPoint>, request: String): String {
        routes++
        if (hang) CompletableDeferred<Unit>().await()
        error?.let { throw RoutingException(it) }
        return JSONObject().put("trip", JSONObject()
            .put("summary", JSONObject().put("length", 1.1).put("time", 60))
            .put("legs", JSONArray().put(JSONObject().put("shape", "_ibE_ibE_ibE_ibE").put("maneuvers", JSONArray()
                .put(JSONObject().put("type", 1).put("begin_shape_index", 0))
                .put(JSONObject().put("type", 4).put("begin_shape_index", 1)))))).toString()
    }
    override suspend fun trace(points: List<GeoPoint>, request: String) = traceAnswer ?: throw RoutingException(RoutingError.NO_ROUTE)
}

@OptIn(ExperimentalCoroutinesApi::class)
class HybridRoutingTest {
    private val request = RouteRequest(A, B)
    private val server = Server()
    private val phone = Phone(Coverage.FULL)

    private fun hybrid(mode: RoutingMode = RoutingMode.AUTO, to: Server = server) = HybridRoutingProvider(mode, OfflineRoutingProvider(phone), to)

    private suspend fun error(block: suspend () -> Unit): RoutingError? = try {
        block()
        null
    } catch (e: RoutingException) {
        e.error
    }

    @Test
    fun autoPrefersThePhoneWhereItCovers() = runTest {
        val route = hybrid().route(request).single()
        assertEquals(RouteSource.OFFLINE, route.source)
        assertFalse(route.fallback)
        assertTrue(server.asked.isEmpty())
    }

    @Test
    fun autoWithoutDataIsTheServer() = runTest {
        phone.coverage = Coverage.NONE
        assertEquals(RouteSource.ONLINE, hybrid().route(request).single().source)
        assertEquals(0, phone.routes)
        assertFalse(HybridRoutingProvider(RoutingMode.AUTO, null, server).route(request).single().fallback)
        // The server's own reasons pass through, so nothing changes for somebody who has only a server.
        server.error = RoutingError.RATE_LIMITED
        assertEquals(RoutingError.RATE_LIMITED, error { hybrid().route(request) })
    }

    @Test
    fun autoFallsBackToTheServerAndSaysSo() = runTest {
        phone.error = RoutingError.OFFLINE_DAMAGED
        val route = hybrid().route(request).single()
        assertEquals(RouteSource.ONLINE, route.source)
        assertTrue(route.fallback)
    }

    @Test
    fun aGapOnTheWayAsksTheServerFirst() = runTest {
        phone.coverage = Coverage.PARTIAL
        assertEquals(RouteSource.ONLINE, hybrid().route(request).single().source)
        server.error = RoutingError.NETWORK
        val route = hybrid().route(request).single()
        assertEquals(RouteSource.OFFLINE, route.source)
        assertTrue(route.fallback)
    }

    @Test
    fun noInternetAndNoDataIsSaid() = runTest {
        phone.coverage = Coverage.NONE
        server.error = RoutingError.NETWORK
        assertEquals(RoutingError.NO_OFFLINE_DATA, error { hybrid().route(request) })
    }

    @Test
    fun withoutAServerThePhonesReasonIsShown() = runTest {
        phone.error = RoutingError.NO_ROUTE
        assertEquals(RoutingError.NO_ROUTE, error { hybrid(to = Server(destinationHost = null)).route(request) })
        // Both failed, the server only because there is no connection.
        assertEquals(RoutingError.NO_ROUTE, error { hybrid(to = Server(RoutingError.NETWORK)).route(request) })
    }

    @Test
    fun theFixedModesNeverAskTheOther() = runTest {
        phone.error = RoutingError.NO_ROUTE
        assertEquals(RoutingError.NO_ROUTE, error { hybrid(RoutingMode.OFFLINE_ONLY).route(request) })
        phone.coverage = Coverage.PARTIAL
        assertEquals(RoutingError.NO_OFFLINE_DATA, error { hybrid(RoutingMode.OFFLINE_ONLY).route(request) })
        assertNull(hybrid(RoutingMode.OFFLINE_ONLY).destinationHost)
        assertTrue(server.asked.isEmpty())
        val before = phone.routes
        hybrid(RoutingMode.ONLINE_ONLY).route(request)
        assertEquals(before, phone.routes)
    }

    @Test
    fun aTripKeepsWhatCalculatedIt() = runTest {
        // Covered by the phone, but the trip began on the server.
        assertEquals(RouteSource.ONLINE, hybrid().route(request.copy(keep = RouteSource.ONLINE)).single().source)
        assertEquals(0, phone.routes)
        phone.coverage = Coverage.PARTIAL
        assertEquals(RouteSource.OFFLINE, hybrid().route(request.copy(keep = RouteSource.OFFLINE)).single().source)
        assertEquals(1, server.asked.size)
    }

    @Test
    fun aSlowEngineIsGivenUp() = runTest {
        phone.hang = true
        assertEquals(RoutingError.TIMEOUT, error { OfflineRoutingProvider(phone, 5_000).route(request) })
        assertTrue(HybridRoutingProvider(RoutingMode.AUTO, OfflineRoutingProvider(phone, 5_000), server).route(request).single().fallback)
    }

    @Test
    fun theProfileNamesTheCosting() {
        val json = JSONObject(ValhallaJson.request(request.copy(profile = RouteProfile.TRUCK, avoidTolls = true)))
        assertEquals("truck", json.getString("costing"))
        assertEquals(0, json.getJSONObject("costing_options").getJSONObject("truck").getInt("use_tolls"))
    }

    @Test
    fun matchingMovesAPositionOntoItsRoadOrLeavesIt() = runTest {
        val offline = OfflineRoutingProvider(phone)
        val trace = listOf(LocationFix(A), LocationFix(A.copy(lat = 13.7005), bearingDeg = 5f))
        fun answer(lat: Double, type: String = "matched") = JSONObject().put("matched_points", JSONArray()
            .put(JSONObject().put("lat", 13.7).put("lon", 100.5).put("type", "matched"))
            .put(JSONObject().put("lat", lat).put("lon", 100.5).put("type", type))).toString()
        phone.traceAnswer = answer(13.7006)
        val moved = offline.match(trace, RouteProfile.CAR)!!
        assertEquals(13.7006, moved.point.lat, 1e-9)
        assertEquals(5f, moved.bearingDeg)
        phone.traceAnswer = answer(13.7100)
        assertNull(offline.match(trace, RouteProfile.CAR))
        phone.traceAnswer = answer(13.7006, "unmatched")
        assertNull(offline.match(trace, RouteProfile.CAR))
        phone.traceAnswer = null
        assertNull(offline.match(trace, RouteProfile.CAR))
    }

    @Test
    fun aRerouteStaysOfflineAndStartsOnTheRoad() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        var now = 0L
        val asked = mutableListOf<RouteRequest>()
        val provider = object : RoutingProvider {
            override val name = "fake"
            override val destinationHost: String? = null
            override suspend fun route(request: RouteRequest): List<Route> {
                asked += request
                return listOf(straight().copy(source = RouteSource.OFFLINE))
            }
        }
        val onRoad = GeoPoint(13.7051, 100.5101)
        val session = NavigationSession(scope, { provider }, object : NavTexts {
            override fun instruction(maneuver: RouteManeuver) = ""
            override fun distance(meters: Double) = ""
            override fun duration(seconds: Double) = ""
            override fun arrivalTime(secondsFromNow: Double) = ""
        }, { RouteOptions(profile = RouteProfile.MOTORCYCLE) }, { now }, {
            object : RoadMatcher {
                override suspend fun match(trace: List<LocationFix>, profile: RouteProfile) = trace.last().copy(point = onRoad)
            }
        })
        session.plan(A, Destination(B, "b"))
        scope.advanceUntilIdle()
        session.start()
        repeat(4) {
            now += 1000
            session.onLocation(LocationFix(GeoPoint(13.705, 100.51), 5f, 90f, 10f, now))
        }
        scope.advanceUntilIdle()
        assertEquals(2, asked.size)
        assertNull(asked[0].keep)
        assertEquals(RouteSource.OFFLINE, asked[1].keep)
        assertEquals(RouteProfile.MOTORCYCLE, asked[1].profile)
        assertEquals(onRoad, asked[1].origin)
    }

    @Test
    fun reroutesOnThePhoneNeedNotWaitForAServer() {
        val manager = RerouteManager()
        manager.onRequest(0)
        assertFalse(manager.mayRequest(6_000))
        assertTrue(manager.mayRequest(6_000, local = true))
    }

    @Test
    fun whatTheServerSaidIsNotHiddenByAMissingRegion() = runTest {
        phone.coverage = Coverage.PARTIAL
        phone.error = RoutingError.NO_OFFLINE_DATA
        server.error = RoutingError.RATE_LIMITED
        assertEquals(RoutingError.RATE_LIMITED, error { hybrid().route(request) })
        server.error = RoutingError.NETWORK
        assertEquals(RoutingError.NO_OFFLINE_DATA, error { hybrid().route(request) })
    }
}
