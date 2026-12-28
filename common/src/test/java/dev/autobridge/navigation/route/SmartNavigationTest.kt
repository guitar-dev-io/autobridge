package dev.autobridge.navigation.route

import dev.autobridge.design.AppearanceSpec
import dev.autobridge.design.ThemeResolver
import dev.autobridge.navigation.Maneuver
import dev.autobridge.navigation.NavLane
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.tan

/** The three map scenes, lanes and posted limits. */
@OptIn(ExperimentalCoroutinesApi::class)
class SmartNavigationTest {
    private val points = listOf(GeoPoint(13.70, 100.50), GeoPoint(13.705, 100.50), GeoPoint(13.71, 100.50), GeoPoint(13.71, 100.51))
    private val lanes = listOf(NavLane(listOf(Maneuver.STRAIGHT)), NavLane(listOf(Maneuver.TURN_RIGHT), Maneuver.TURN_RIGHT))
    private val route = Route(points, listOf(
        RouteManeuver(Maneuver.STRAIGHT, 0, distanceM = 1110.0, durationSec = 100.0),
        RouteManeuver(Maneuver.TURN_RIGHT, 2, distanceM = 1080.0, durationSec = 100.0, lanes = lanes),
        RouteManeuver(Maneuver.DESTINATION, 3, isArrival = true)
    ), 2190.0, 200.0)

    private fun state(toNext: Double, kind: Maneuver = Maneuver.TURN_RIGHT, off: Boolean = false) = SessionState(
        SessionPhase.ACTIVE, routes = listOf(route), progress = RouteProgress(points[0], 0, 0.0, 5_000.0, 100.0,
            RouteManeuver(kind, 2), toNext, 0f, off, false))

    @Test
    fun `the junction starts earlier at speed and never for driving straight on`() {
        assertEquals(MapScene.DRIVING, MapCamera.scene(state(300.0), 10f))
        assertEquals(MapScene.JUNCTION, MapCamera.scene(state(300.0), 25f))
        assertEquals(MapScene.JUNCTION, MapCamera.scene(state(150.0), 0f))
        assertEquals(MapScene.DRIVING, MapCamera.scene(state(150.0, Maneuver.STRAIGHT), 10f))
        assertEquals(MapScene.DRIVING, MapCamera.scene(state(150.0, off = true), 10f))
        assertEquals(MapScene.OVERVIEW, MapCamera.scene(SessionState(SessionPhase.PREVIEW, routes = listOf(route)), 0f))
    }

    @Test
    fun `the map widens steadily with speed and closes in at a turn`() {
        val zooms = (0..40).map { MapCamera.zoom(MapScene.DRIVING, it.toFloat(), 2_000.0, true) }
        assertEquals(16.5, zooms.first(), 0.0)
        assertEquals(14.75, zooms.last(), 0.0)
        assertTrue(zooms.zipWithNext().all { (a, b) -> b <= a && a - b <= 0.25 })
        assertTrue(MapCamera.zoom(MapScene.JUNCTION, 25f, 200.0, true) > zooms.first())
        assertEquals(16.0, MapCamera.zoom(MapScene.JUNCTION, 25f, 50.0, false), 0.0)
        assertEquals(0.0, MapCamera.tilt(MapScene.OVERVIEW, true), 0.0)
    }

    @Test
    fun `an overview holds the whole route clear of the cards`() {
        val width = 700.0
        val height = 600.0
        val framed = MapCamera.fit(points, width, height, 30.0, 90.0, 40.0, 110.0)!!
        val world = 512 * 2.0.pow(framed.zoom)
        fun y(lat: Double) = 0.5 - ln(tan(PI / 4 + Math.toRadians(lat) / 2)) / (2 * PI)
        for (p in points) {
            val x = width / 2 + (p.lon - framed.centre.lon) / 360 * world
            val down = height / 2 + (y(p.lat) - y(framed.centre.lat)) * world
            assertTrue("$x", x in 29.9..660.1)
            assertTrue("$down", down in 89.9..490.1)
        }
        assertNull(MapCamera.fit(points, 100.0, 100.0, 60.0, 0.0, 60.0, 0.0))
        // One point only still has a sensible zoom.
        assertEquals(16.0, MapCamera.fit(points.take(1), width, height, 0.0, 0.0, 0.0, 0.0)!!.zoom, 0.0)
    }

    private fun trip(lanes: JSONArray?) = JSONObject().put("trip", JSONObject()
        .put("summary", JSONObject().put("length", 1.0).put("time", 60))
        .put("legs", JSONArray().put(JSONObject().put("shape", Geo.encodePolyline(points)).put("maneuvers", JSONArray().put(
            JSONObject().put("type", 15).put("begin_shape_index", 2).put("time", 1).put("length", 1).apply { lanes?.let { put("lanes", it) } }
        ))))).toString()

    @Test
    fun `lanes are read as Valhalla sends them, and left out when they give no advice`() {
        // As the public server answered for Asok Montri Road onto Sukhumvit.
        val sent = JSONArray("""[{"directions":8,"active":8},{"directions":2},{"directions":66}]""")
        assertEquals(listOf(
            NavLane(listOf(Maneuver.TURN_LEFT), Maneuver.TURN_LEFT), NavLane(listOf(Maneuver.STRAIGHT)),
            NavLane(listOf(Maneuver.STRAIGHT, Maneuver.TURN_RIGHT))
        ), ValhallaJson.routes(trip(sent)).single().maneuvers.single().lanes)
        assertTrue(ValhallaJson.routes(trip(JSONArray("""[{"directions":2},{"directions":2}]"""))).single().maneuvers.single().lanes.isEmpty())
        assertTrue(ValhallaJson.routes(trip(null)).single().maneuvers.single().lanes.isEmpty())
        assertTrue(JSONObject(ValhallaJson.request(RouteRequest(points[0], points[3]))).getBoolean("turn_lanes"))
    }

    @Test
    fun `limits are per segment, unknown where not posted, and refused for another shape`() {
        val body = """{"edges":[{"speed_limit":60,"begin_shape_index":0,"end_shape_index":1},
            {"begin_shape_index":1,"end_shape_index":2},{"speed_limit":"unlimited","begin_shape_index":2,"end_shape_index":3}]}"""
        assertArrayEquals(intArrayOf(60, 0, 0), ValhallaJson.limits(body, 4))
        assertNull(ValhallaJson.limits(body, 9))
        assertNull(ValhallaJson.limits("{}", 4))
        assertEquals(points, Geo.decodePolyline(JSONObject(ValhallaJson.limitsRequest(points, RouteProfile.CAR)).getString("encoded_polyline")))
    }

    @Test
    fun `a long route is asked for in stretches that join up`() {
        val long = Route((0..300).map { GeoPoint(13.0 + it * 0.01, 100.5) }, emptyList(), 0.0, 0.0)
        var known = SpeedLimits.none(long)
        var asked = 0
        while (known.knownUntil < long.points.size - 1) {
            val end = SpeedLimits.stretchEnd(long, known.knownUntil)
            assertTrue(long.cumulativeM[end] - long.cumulativeM[known.knownUntil] < SpeedLimits.STRETCH_M + 2_000)
            known = known.plus(IntArray(end - known.knownUntil) { 80 })
            asked++
        }
        assertTrue(asked in 4..6)
        assertEquals(80, known.at(299))
        assertNull(known.at(300))
    }

    private object Texts : NavTexts {
        override fun instruction(maneuver: RouteManeuver) = maneuver.kind.name
        override fun distance(meters: Double) = "$meters"
        override fun duration(seconds: Double) = "$seconds"
        override fun arrivalTime(secondsFromNow: Double) = "soon"
    }

    private fun guide(limits: Boolean, answer: IntArray?, check: suspend (NavigationSession, () -> Int, (Long) -> Unit, () -> Unit) -> Unit) =
        runTest(StandardTestDispatcher()) {
            var now = 0L
            var asked = 0
            val provider = object : RoutingProvider {
                override val name = "fake"
                override val destinationHost = "fake"
                override suspend fun route(request: RouteRequest) = listOf(route)
                override suspend fun speedLimits(points: List<GeoPoint>, profile: RouteProfile, source: RouteSource): IntArray? {
                    asked++
                    return answer
                }
            }
            val session = NavigationSession(this, { provider }, Texts, { RouteOptions(speedLimits = limits) }, { now })
            session.plan(points[0], Destination(points[3], "End"))
            advanceUntilIdle()
            session.start()
            check(session, { asked }, { now += it }, { advanceUntilIdle() })
            session.stop()
        }

    private fun NavigationSession.at(lat: Double, lon: Double = 100.50) = onLocation(LocationFix(GeoPoint(lat, lon), 5f, null, 10f, 0))

    @Test
    fun `guidance carries the limit of the stretch being driven, asked for once`() = guide(true, intArrayOf(60, 0, 80)) { session, asked, _, settle ->
        session.at(13.702)
        settle()
        assertEquals(60, session.guidance.value!!.info!!.speedLimitKmh)
        session.at(13.707)
        settle()
        assertNull("not posted there", session.guidance.value!!.info!!.speedLimitKmh)
        session.at(13.71, 100.505)
        settle()
        assertEquals(80, session.guidance.value!!.info!!.speedLimitKmh)
        assertEquals(1, asked())
    }

    @Test
    fun `a server without limits is left alone after a few tries, and guidance goes on`() = guide(true, null) { session, asked, wait, settle ->
        repeat(10) {
            session.at(13.702)
            settle()
            wait(20_000)
        }
        assertEquals(3, asked())
        assertEquals(Maneuver.TURN_RIGHT, session.guidance.value!!.info!!.maneuver)
    }

    @Test
    fun `nothing is asked where no speed is shown`() = guide(false, intArrayOf(60, 60, 60)) { session, asked, _, settle ->
        session.at(13.702)
        settle()
        assertEquals(0, asked())
    }

    @Test
    fun `lanes show only while their turn is near`() = guide(false, null) { session, _, _, _ ->
        session.at(13.702)
        assertTrue(session.guidance.value!!.info!!.lanes.isEmpty())
        session.at(13.708)
        assertEquals(lanes, session.guidance.value!!.info!!.lanes)
    }

    @Test
    fun `places and the arrow are in the style only when asked for, and parking only near the end`() {
        val palette = ThemeResolver.resolve(AppearanceSpec(), true)
        fun layers(json: String) = JSONObject(json).getJSONArray("layers").let { all -> (0 until all.length()).map { all.getJSONObject(it).getString("id") } }
        assertTrue(layers(MapStyle.build(palette, "t", "g")).none { it == "places" || it == "vehicle" })
        assertTrue(layers(MapStyle.build(palette, "t", "g", arrow = true, places = setOf(MapPlace.FUEL))).containsAll(listOf("places", "vehicle")))
        assertTrue(MapPlace.PARKING !in MapPlace.wanted(state(300.0)))
        val near = state(300.0).let { it.copy(progress = it.progress!!.copy(remainingM = 900.0)) }
        assertTrue(MapPlace.PARKING in MapPlace.wanted(near))
    }

    @Test
    fun `a road's name is preferred to its number`() {
        fun street(vararg names: String): String? {
            val trip = """{"trip":{"legs":[{"shape":"${Geo.encodePolyline(listOf(GeoPoint(13.7, 100.5), GeoPoint(13.71, 100.5)))}",
                "maneuvers":[{"type":10,"begin_shape_index":0,"street_names":${org.json.JSONArray(names.toList())}}]}],
                "summary":{"length":1.1,"time":60}}}"""
            return ValhallaJson.routes(trip).single().maneuvers.single().street
        }
        assertEquals("ถนนสุขุมวิท", street("3", "ถนนสุขุมวิท"))
        assertEquals("ซอยสุขุมวิท 21", street("AH2", "ซอยสุขุมวิท 21"))
        assertEquals("34", street("34"))
        assertEquals(null, street())
    }
}
