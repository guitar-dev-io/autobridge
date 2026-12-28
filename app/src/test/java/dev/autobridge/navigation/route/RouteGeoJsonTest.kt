package dev.autobridge.navigation.route

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteGeoJsonTest {
    private val route = Route(List(1000) { GeoPoint(13.0 + it * 0.001, 100.0) }, emptyList(), 100_000.0, 5_000.0)
    private val routes = listOf(route)

    private fun at(segment: Int) = GeoPoint(13.0 + segment * 0.001 + 0.0005, 100.0)

    private fun sources(segment: Int?, phase: SessionPhase = SessionPhase.ACTIVE) = RouteGeoJson.sources(
        SessionState(phase, routes = routes, progress = segment?.let {
            RouteProgress(at(it), it, 0.0, 0.0, 0.0, null, 0.0, 0f, offRoute = false, arrived = false)
        }), null)

    /** Latitudes of the line in [json], none when it is empty. */
    private fun line(json: String?): List<Double> {
        val features = JSONObject(json!!).getJSONArray("features")
        if (features.length() == 0) return emptyList()
        val points = features.getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates")
        return List(points.length()) { points.getJSONArray(it).getDouble(1) }
    }

    @Test
    fun theFourPartsMakeOneRouteWithoutGaps() {
        for (segment in listOf(0, 199, 200, 650, 998)) {
            val parts = sources(segment)
            val done = line(parts[MapStyle.DONE_SOURCE])
            val doneNear = line(parts[MapStyle.DONE_NEAR_SOURCE])
            val near = line(parts[MapStyle.NEAR_SOURCE])
            val far = line(parts[MapStyle.ROUTE_SOURCE])
            assertEquals(at(segment).lat, doneNear.last(), 1e-9)
            assertEquals(at(segment).lat, near.first(), 1e-9)
            if (done.isEmpty()) assertEquals(route.points.first().lat, doneNear.first(), 1e-9) else {
                assertEquals(route.points.first().lat, done.first(), 1e-9)
                assertEquals(done.last(), doneNear.first(), 1e-9)
            }
            if (far.isEmpty()) assertEquals(route.points.last().lat, near.last(), 1e-9) else {
                assertEquals(near.last(), far.first(), 1e-9)
                assertEquals(route.points.last().lat, far.last(), 1e-9)
            }
            assertTrue(near.size <= 402 && doneNear.size <= 202)
        }
    }

    @Test
    fun theLongPartsAreWrittenOnceAStretch() {
        val first = sources(210)
        val next = sources(211)
        assertSame(first[MapStyle.ROUTE_SOURCE], next[MapStyle.ROUTE_SOURCE])
        assertSame(first[MapStyle.DONE_SOURCE], next[MapStyle.DONE_SOURCE])
        assertNotSame(first[MapStyle.NEAR_SOURCE], next[MapStyle.NEAR_SOURCE])
        assertNotSame(first[MapStyle.ROUTE_SOURCE], sources(401)[MapStyle.ROUTE_SOURCE])
    }

    @Test
    fun aPreviewIsTheWholeRoute() {
        val parts = sources(null, SessionPhase.PREVIEW)
        assertEquals(1000, line(parts[MapStyle.ROUTE_SOURCE]).size)
        assertTrue(line(parts[MapStyle.NEAR_SOURCE]).isEmpty())
    }

    @Test
    fun aPictureCarriesOnlyTheWayNearby() {
        val state = SessionState(SessionPhase.ACTIVE, routes = routes,
            progress = RouteProgress(at(500), 500, 0.0, 0.0, 0.0, null, 0.0, 0f, offRoute = false, arrived = false))
        val parts = RouteGeoJson.picture(state, null, at(500))
        val ahead = line(parts[MapStyle.ROUTE_SOURCE])
        val done = line(parts[MapStyle.DONE_SOURCE])
        assertEquals(at(500).lat, ahead.first(), 1e-9)
        assertEquals(at(500).lat, done.last(), 1e-9)
        assertTrue(ahead.last() > 13.67 && ahead.last() < 13.70)
        assertTrue(done.first() < 13.33 && done.first() > 13.30)
        // Seen as a whole it reaches both ends.
        val whole = RouteGeoJson.picture(state, null, null)
        assertEquals(route.points.last().lat, line(whole[MapStyle.ROUTE_SOURCE]).last(), 1e-9)
        assertEquals(route.points.first().lat, line(whole[MapStyle.DONE_SOURCE]).first(), 1e-9)
    }
}
