package dev.autobridge.navigation.route

import dev.autobridge.design.ThemePreset
import dev.autobridge.navigation.Maneuver
import dev.autobridge.navigation.NavStatus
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

/** The encoder half of the polyline format, so fixtures can be written as positions. */
private fun encode(points: List<GeoPoint>): String {
    val out = StringBuilder()
    var lastLat = 0L
    var lastLon = 0L
    fun value(v: Long) {
        var u = if (v < 0) (v shl 1).inv() else v shl 1
        while (u >= 0x20) {
            out.append(((0x20L or (u and 0x1f)) + 63).toInt().toChar())
            u = u shr 5
        }
        out.append((u + 63).toInt().toChar())
    }
    for (p in points) {
        val lat = Math.round(p.lat * 1e6)
        val lon = Math.round(p.lon * 1e6)
        value(lat - lastLat)
        value(lon - lastLon)
        lastLat = lat
        lastLon = lon
    }
    return out.toString()
}

// North along a road, then east: about 1.11 km and 1.08 km.
private val START = GeoPoint(13.7000, 100.5000)
private val CORNER = GeoPoint(13.7100, 100.5000)
private val END = GeoPoint(13.7100, 100.5100)
private val SHAPE = listOf(START, GeoPoint(13.7050, 100.5000), CORNER, GeoPoint(13.7100, 100.5050), END)

private fun maneuver(type: Int, index: Int, time: Double, km: Double, street: String? = null) =
    JSONObject().put("type", type).put("begin_shape_index", index).put("time", time).put("length", km)
        .apply { if (street != null) put("street_names", JSONArray().put(street)) }

private fun tripJson(): JSONObject = JSONObject()
    .put("summary", JSONObject().put("length", 2.19).put("time", 220))
    .put("legs", JSONArray().put(JSONObject().put("shape", encode(SHAPE)).put("maneuvers", JSONArray()
        .put(maneuver(1, 0, 110.0, 1.11, "Rama IV Road"))
        .put(maneuver(10, 2, 110.0, 1.08, "Sukhumvit Road"))
        .put(maneuver(4, 4, 0.0, 0.0)))))

private val RESPONSE = JSONObject().put("trip", tripJson()).toString()

private fun route() = ValhallaJson.routes(RESPONSE).first()

private object Texts : NavTexts {
    override fun instruction(maneuver: RouteManeuver) = maneuver.kind.name
    override fun distance(meters: Double) = "${meters.toInt()} m"
    override fun duration(seconds: Double) = "${(seconds / 60).toInt()} min"
    override fun arrivalTime(secondsFromNow: Double) = "soon"
}

class PolylineTest {
    @Test
    fun roundTrip() {
        val decoded = Geo.decodePolyline(encode(SHAPE))
        assertEquals(SHAPE.size, decoded.size)
        assertEquals(END.lat, decoded.last().lat, 1e-6)
        assertEquals(END.lon, decoded.last().lon, 1e-6)
    }

    @Test(expected = IllegalArgumentException::class)
    fun truncatedIsRefused() {
        Geo.decodePolyline(encode(SHAPE).dropLast(1) + "_")
    }
}

class ValhallaTest {
    private val provider = ValhallaRoutingProvider("https://route.example/valhalla/") { _, _ -> 200 to RESPONSE }

    @Test
    fun requestCarriesOptions() {
        val body = JSONObject(ValhallaJson.request(RouteRequest(START, END, listOf(CORNER), avoidTolls = true,
            avoidHighways = true, alternatives = 2, headingDeg = 90)))
        assertEquals(3, body.getJSONArray("locations").length())
        assertEquals(90, body.getJSONArray("locations").getJSONObject(0).getInt("heading"))
        assertEquals(0, body.getJSONObject("costing_options").getJSONObject("auto").getInt("use_tolls"))
        assertEquals(0, body.getJSONObject("costing_options").getJSONObject("auto").getInt("use_highways"))
        // Valhalla has no alternatives for a route with stops.
        assertFalse(body.has("alternates"))
        assertEquals(2, JSONObject(ValhallaJson.request(RouteRequest(START, END, alternatives = 2))).getInt("alternates"))
    }

    @Test
    fun parsesTripAndAlternates() {
        val both = JSONObject(RESPONSE).put("alternates", JSONArray().put(JSONObject().put("trip", tripJson())))
        val routes = ValhallaJson.routes(both.toString())
        assertEquals(2, routes.size)
        val route = routes.first()
        assertEquals(2190.0, route.distanceM, 0.1)
        assertEquals(Maneuver.TURN_RIGHT, route.maneuvers[1].kind)
        assertEquals("Sukhumvit Road", route.maneuvers[1].street)
        assertTrue(route.maneuvers.last().isArrival)
    }

    @Test
    fun endpointMustBeHttpsUnlessLocal() {
        assertEquals("route.example", provider.destinationHost)
        assertEquals("192.168.1.5", ValhallaRoutingProvider.hostOf("http://192.168.1.5:8002"))
        assertNull(ValhallaRoutingProvider.hostOf("http://route.example"))
        assertNull(ValhallaRoutingProvider.hostOf(""))
    }

    @Test
    fun errorsAreTyped() = runTest {
        suspend fun error(status: Int, body: String = "") = try {
            ValhallaRoutingProvider("https://a.test") { _, _ -> status to body }.route(RouteRequest(START, END))
            null
        } catch (e: RoutingException) {
            e.error
        }
        assertEquals(RoutingError.NO_ROUTE, error(400))
        assertEquals(RoutingError.RATE_LIMITED, error(429))
        assertEquals(RoutingError.SERVER, error(503))
        assertEquals(RoutingError.BAD_RESPONSE, error(200, "<html>"))
    }
}

class ProgressTest {
    private fun fix(p: GeoPoint, at: Long = 0, accuracy: Float = 5f) = LocationFix(p, accuracy, null, null, at)

    @Test
    fun countsDownToTheTurn() {
        val tracker = RouteProgressTracker(route())
        val progress = tracker.update(fix(GeoPoint(13.7050, 100.50001)))!!
        assertEquals(Maneuver.TURN_RIGHT, progress.next!!.kind)
        assertEquals(556.0, progress.distanceToNextM, 5.0)
        assertEquals(1638.0, progress.remainingM, 15.0)
        assertEquals(165.0, progress.remainingSec, 3.0)
        assertFalse(progress.offRoute)
    }

    @Test
    fun offRouteNeedsSeveralFixesAndVagueOnesAreIgnored() {
        val tracker = RouteProgressTracker(route())
        val away = GeoPoint(13.7050, 100.5030)
        assertFalse(tracker.update(fix(away))!!.offRoute)
        assertNull(tracker.update(fix(away, accuracy = 500f)))
        assertFalse(tracker.update(fix(away))!!.offRoute)
        assertTrue(tracker.update(fix(away))!!.offRoute)
    }

    @Test
    fun arrives() {
        val tracker = RouteProgressTracker(route())
        tracker.update(fix(CORNER))
        assertTrue(tracker.update(fix(END))!!.arrived)
    }

    @Test
    fun rerouteIsRateLimited() {
        val manager = RerouteManager(minGapMs = 15_000)
        assertTrue(manager.mayRequest(0))
        manager.onRequest(0)
        assertFalse(manager.mayRequest(14_999))
        assertTrue(manager.mayRequest(15_000))
        manager.onFailure()
        assertFalse(manager.mayRequest(29_999))
        assertTrue(manager.mayRequest(30_000))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SessionTest {
    private var now = 0L
    private val requests = mutableListOf<RouteRequest>()
    private var answer: CompletableDeferred<List<Route>>? = null

    private val provider = object : RoutingProvider {
        override val name = "fake"
        override val destinationHost = "fake"
        override suspend fun route(request: RouteRequest): List<Route> {
            requests += request
            return answer?.await() ?: listOf(route())
        }
    }

    private fun TestScope.session() =
        NavigationSession(this, { provider }, Texts, { RouteOptions() }, { now })

    private fun fix(p: GeoPoint) = LocationFix(p, 5f, null, null, now)

    @Test
    fun previewThenGuideThenArrive() = runTest(StandardTestDispatcher()) {
        val session = session()
        session.plan(START, Destination(END, "End"))
        advanceUntilIdle()
        assertEquals(SessionPhase.PREVIEW, session.state.value.phase)
        assertNull(session.guidance.value)
        session.start()
        session.onLocation(fix(GeoPoint(13.7050, 100.5000)))
        val info = session.guidance.value!!.info!!
        assertEquals(Maneuver.TURN_RIGHT, info.maneuver)
        assertEquals("Sukhumvit Road", info.roadName)
        assertEquals("550 m", info.nextDistance!!.text)
        session.onLocation(fix(END))
        assertEquals(NavStatus.ARRIVED, session.guidance.value!!.status)
        session.stop()
        assertNull(session.guidance.value)
    }

    @Test
    fun offRouteReroutesOnceAndShowsNoOldTurn() = runTest(StandardTestDispatcher()) {
        val session = session()
        session.plan(START, Destination(END, "End"))
        advanceUntilIdle()
        session.start()
        answer = CompletableDeferred()
        repeat(6) {
            now += 1_000
            session.onLocation(fix(GeoPoint(13.7050, 100.5030)))
        }
        testScheduler.runCurrent()
        assertEquals(2, requests.size)
        assertEquals(NavStatus.REROUTING, session.guidance.value!!.status)
        assertNull(session.guidance.value!!.info!!.maneuver)
        answer!!.completeExceptionally(RoutingException(RoutingError.NETWORK))
        advanceUntilIdle()
        assertEquals(RoutingError.NETWORK, session.state.value.error)
        assertEquals(NavStatus.WAITING, session.guidance.value!!.status)
        session.stop()
    }

    @Test
    fun lostGpsDropsGuidance() = runTest(StandardTestDispatcher()) {
        val session = session()
        session.plan(START, Destination(END, "End"))
        advanceUntilIdle()
        session.start()
        session.onLocation(fix(START))
        now += NavigationSession.GPS_LOST_MS
        session.tick()
        assertEquals(NavStatus.NO_GPS, session.guidance.value!!.status)
        assertNull(session.guidance.value!!.info)
        session.onLocation(fix(START))
        assertEquals(NavStatus.ACTIVE, session.guidance.value!!.status)
        session.stop()
    }

    @Test
    fun cancelDropsTheRequest() = runTest(StandardTestDispatcher()) {
        answer = CompletableDeferred()
        val session = session()
        session.plan(START, Destination(END, "End"))
        testScheduler.runCurrent()
        session.stop()
        answer!!.complete(listOf(route()))
        advanceUntilIdle()
        assertEquals(SessionPhase.IDLE, session.state.value.phase)
    }
}

class SearchAndStyleTest {
    @Test
    fun coordinatesNeedNoServer() = runTest {
        val geocoder = NominatimGeocoder("", { _, _ -> error("no request expected") }, "th")
        assertEquals(GeoPoint(13.7563, 100.5018), geocoder.search(" 13.7563, 100.5018 ").single().point)
        assertNull(NominatimGeocoder.coordinates("95, 100"))
        assertEquals(GeoPoint(13.7466, 100.5347), NominatimGeocoder.coordinates("13.7466,100.5347(Siam)"))
    }

    @Test
    fun searchesOncePerQueryAndEncodesIt() = runTest {
        val urls = mutableListOf<String>()
        val geocoder = NominatimGeocoder("https://geo.test", { url, _ ->
            urls += url
            200 to """[{"lat":"13.7","lon":"100.5","display_name":"วัดอรุณ, กรุงเทพ"}]"""
        }, "th", { 10_000L })
        assertEquals("วัดอรุณ, กรุงเทพ", geocoder.search("วัดอรุณ").single().label)
        geocoder.search("วัดอรุณ")
        assertEquals(1, urls.size)
        assertTrue(urls.single().startsWith("https://geo.test/search?format=jsonv2"))
    }

    @Test
    fun styleFollowsTheTheme() {
        val palettes = ThemePreset.entries.map { dev.autobridge.design.ThemeResolver.resolve(
            dev.autobridge.design.AppearanceSpec(preset = it), true) }
        val styles = palettes.map { MapStyle.build(it, "https://tiles.test/planet", "https://tiles.test/{fontstack}/{range}.pbf") }
        styles.forEachIndexed { i, style ->
            val json = JSONObject(style)
            assertEquals(8, json.getInt("version"))
            val background = json.getJSONArray("layers").getJSONObject(0).getJSONObject("paint").getString("background-color")
            assertEquals("#%06x".format(palettes[i].background and 0xFFFFFF), background)
        }
    }

    /** By day grey lines on white were hard to tell apart: the land is tinted and every road has an edge. */
    @Test
    fun byDayRoadsStandOutFromTheLand() {
        ThemePreset.entries.map { dev.autobridge.design.ThemeResolver.resolve(
            dev.autobridge.design.AppearanceSpec(preset = it, mode = dev.autobridge.design.ThemeMode.LIGHT)) }.forEach { palette ->
            val layers = JSONObject(MapStyle.build(palette, "t", "g")).getJSONArray("layers")
            val byId = (0 until layers.length()).map(layers::getJSONObject).associateBy { it.getString("id") }
            fun light(id: String, key: String) = byId.getValue(id).getJSONObject("paint").getString(key).drop(1).toInt(16)
                .let { 0.2126 * (it shr 16 and 255) + 0.7152 * (it shr 8 and 255) + 0.0722 * (it and 255) }
            val land = light("background", "background-color")
            assertTrue(light("road-main", "line-color") - land > 10)
            assertTrue(land - light("road-main-edge", "line-color") > 40)
            assertTrue(land - light("road-minor-edge", "line-color") > 15)
        }
    }
}

class SimulatorTest {
    @Test
    fun `a simulated drive stays on the route and arrives`() {
        val route = route()
        val drive = RouteSimulator(route)
        val tracker = RouteProgressTracker(route)
        var time = 0L
        var last: RouteProgress? = null
        while (true) {
            val fix = drive.next(time) ?: break
            last = tracker.update(fix)
            assertFalse(last!!.offRoute)
            time += 1_000L
            assertTrue(time < 3_600_000L)
        }
        assertTrue(last!!.arrived)
    }

    @Test
    fun `it gathers speed on a straight road and slows for the corner`() {
        val points = (0..30).map { GeoPoint(13.0 + it * 0.001, 100.0) } + (1..5).map { GeoPoint(13.03, 100.0 + it * 0.001) }
        val turns = listOf(RouteManeuver(Maneuver.STRAIGHT, 0), RouteManeuver(Maneuver.TURN_RIGHT, 30),
            RouteManeuver(Maneuver.DESTINATION, 35, isArrival = true))
        val drive = RouteSimulator(Route(points, turns, 3_880.0, 200.0), fixedMps = 33.0)
        val fixes = generateSequence { drive.next(0L) }.take(1_000).toList()
        assertEquals(33f, fixes.maxOf { it.speedMps!! }, 0.01f)
        assertTrue(fixes.first().speedMps!! < 6f)
        val corner = fixes.first { it.point.lon > 100.0 }
        assertTrue("${corner.speedMps}", corner.speedMps!! < 12f)
        fixes.zipWithNext { a, b -> assertTrue(kotlin.math.abs(a.speedMps!! - b.speedMps!!) <= 3.01f) }
    }
}

class FixChooserTest {
    private fun fix(at: Long, coarse: Boolean, accuracy: Float? = 30f) =
        LocationFix(GeoPoint(13.7, 100.5), accuracy, null, null, at, coarse)

    @Test fun networkPositionIsUsedOnlyWhileGpsIsSilent() {
        val chooser = FixChooser()
        assertTrue(chooser.accept(fix(0, coarse = true)))
        assertTrue(chooser.accept(fix(1_000, coarse = false)))
        assertFalse(chooser.accept(fix(5_000, coarse = true)))
        assertTrue(chooser.accept(fix(1_000 + NavigationSession.GPS_LOST_MS, coarse = true)))
    }

    @Test fun routeStartsFromANetworkPositionOnlyWhenItIsClose() {
        assertTrue(FixChooser.canStartFrom(fix(0, coarse = true, accuracy = 40f)))
        assertFalse(FixChooser.canStartFrom(fix(0, coarse = true, accuracy = 800f)))
        assertFalse(FixChooser.canStartFrom(fix(0, coarse = true, accuracy = null)))
        assertTrue(FixChooser.canStartFrom(fix(0, coarse = false, accuracy = null)))
    }
}

class FloatingWindowTest {
    private val area = FloatingWindow.Box(0, 50, 1000, 600)

    @Test fun staysInsideTheFreeAreaInEveryCornerAndSize() {
        for (corner in FloatingState.Corner.entries) for (large in listOf(false, true)) for (mini in listOf(false, true)) {
            val box = FloatingWindow.place(area, FloatingState(corner, large, mini), margin = 10, minimizedSide = 64)
            assertTrue(box.left >= area.left && box.right <= area.right)
            assertTrue(box.top >= area.top && box.bottom <= area.bottom)
        }
    }

    @Test fun snapsToTheNearestCornerAndRemembersIt() {
        assertEquals(FloatingState.Corner.TOP_START, FloatingWindow.snap(area, 100f, 100f))
        assertEquals(FloatingState.Corner.BOTTOM_END, FloatingWindow.snap(area, 900f, 600f))
        val state = FloatingState(FloatingState.Corner.TOP_END, large = true)
        assertEquals(state, FloatingState.decode(state.encode()))
        assertEquals(FloatingState(), FloatingState.decode("nonsense"))
    }
}

class RoutePickTest {
    private fun route(vararg points: GeoPoint) = Route(points.toList(), emptyList(), 0.0, 0.0, false)

    @Test fun tapChoosesTheNearestRouteOrNone() {
        val west = route(GeoPoint(13.70, 100.50), GeoPoint(13.80, 100.50))
        val east = route(GeoPoint(13.70, 100.52), GeoPoint(13.80, 100.52))
        assertEquals(1, RoutePick.nearest(listOf(west, east), GeoPoint(13.75, 100.5195), 200.0))
        assertNull(RoutePick.nearest(listOf(west, east), GeoPoint(13.75, 100.51), 200.0))
    }

    @Test fun nearbySearchSendsOnlyTheRoughArea() {
        var asked = ""
        val geocoder = NominatimGeocoder("https://geo.test", { url, _ -> asked = url; 200 to "[]" }, "th")
        kotlinx.coroutines.runBlocking { geocoder.nearby("fuel", GeoPoint(13.816234, 100.560178)) }
        assertTrue(asked, asked.contains("viewbox=100.51,13.87,100.61,13.77") && asked.contains("bounded=1"))
        assertTrue(!asked.contains("13.816"))
    }

    @Test fun reverseLookupReadsOneObjectAndNothing() {
        val answer = """{"lat":"13.81","lon":"100.56","display_name":"Some Road, Bangkok"}"""
        val found = NominatimGeocoder("https://geo.test", { _, _ -> 200 to answer }, "th")
        val nothing = NominatimGeocoder("https://geo.test", { _, _ -> 200 to """{"error":"Unable to geocode"}""" }, "th")
        kotlinx.coroutines.runBlocking {
            assertEquals("Some Road, Bangkok", found.reverse(GeoPoint(13.81, 100.56))?.label)
            assertNull(nothing.reverse(GeoPoint(0.0, 0.0)))
        }
    }

    @Test fun typedSearchPrefersTheRegionAndSendsOnlyThat() {
        val asked = mutableListOf<String>()
        val geocoder = NominatimGeocoder("https://geo.test", { url, _ ->
            asked += url
            200 to if ("bounded=1" in url) """[{"lat":"13.74","lon":"100.53","display_name":"Siam, Bangkok"}]"""
            else """[{"lat":"14.8","lon":"100.8","display_name":"Thailand"}]"""
        }, "th")
        val found = kotlinx.coroutines.runBlocking { geocoder.search("siam", GeoPoint(13.816234, 100.560178)) }
        assertEquals(listOf("Siam, Bangkok", "Thailand"), found.map { it.label })
        assertEquals(2, asked.size)
        asked.forEach { assertTrue(it, "viewbox=100.10,14.30,101.10,13.30" in it && "816" !in it) }
    }
}
