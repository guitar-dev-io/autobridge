package dev.autobridge.navigation.route

import dev.autobridge.navigation.Maneuver
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The side of exits and U-turns, the words of road signs, and warning sooner on fast roads. */
class GuidanceSidesTest {

    @Test
    fun `exits, ramps and U-turns keep their side`() {
        for (type in listOf(18, 20)) assertEquals(Maneuver.EXIT_RIGHT, ValhallaJson.maneuver(type))
        for (type in listOf(19, 21)) assertEquals(Maneuver.EXIT_LEFT, ValhallaJson.maneuver(type))
        assertEquals(Maneuver.UTURN_RIGHT, ValhallaJson.maneuver(12))
        assertEquals(Maneuver.UTURN_LEFT, ValhallaJson.maneuver(13))
    }

    private fun parsed(type: Int, extra: JSONObject.() -> Unit = {}): RouteManeuver {
        val turn = JSONObject().put("type", type).put("begin_shape_index", 0).apply(extra)
        val leg = JSONObject()
            .put("shape", Geo.encodePolyline(listOf(GeoPoint(13.0, 100.0), GeoPoint(13.01, 100.0))))
            .put("maneuvers", JSONArray().put(turn))
        val trip = JSONObject().put("legs", JSONArray().put(leg)).put("summary", JSONObject().put("length", 1.1).put("time", 60))
        return ValhallaJson.routes(JSONObject().put("trip", trip).toString()).single().maneuvers.single()
    }

    private fun elements(vararg texts: String) = JSONArray(texts.map { JSONObject().put("text", it) })

    @Test
    fun `a sign gives its exit number and where it leads`() {
        val sign = parsed(21) {
            put("sign", JSONObject()
                .put("exit_number_elements", elements("4"))
                .put("exit_toward_elements", elements("รามอินทรา", "ชลบุรี"))
                .put("exit_branch_elements", elements("ถนนพัฒนาการ"))
                .put("exit_name_elements", elements("ต่างระดับอาจณรงค์")))
        }.exitSign
        assertEquals(ExitSign("4", listOf("รามอินทรา", "ชลบุรี"), listOf("ถนนพัฒนาการ"), listOf("ต่างระดับอาจณรงค์")), sign)
        assertNull(parsed(21).exitSign)
        assertNull(parsed(21) { put("sign", JSONObject().put("exit_toward_elements", elements(" "))) }.exitSign)
    }

    @Test
    fun `a voice is given only the sign names it can read`() {
        val sign = ExitSign("4", listOf("ชลบุรี", "Rama IV Rd."), listOf("ถ.พัฒนาการ"))
        assertEquals(ExitSign("4", listOf("Rama IV Road")), SpeechPlan.sign(sign, "en"))
        assertEquals(listOf("ถนนพัฒนาการ"), SpeechPlan.sign(sign, "th")!!.branch)
    }

    @Test
    fun `the lanes of a left U-turn point left`() {
        val lanes: JSONObject.() -> Unit = { put("lanes", JSONArray("""[{"directions":256,"active":256},{"directions":2}]""")) }
        assertEquals(Maneuver.UTURN_LEFT, parsed(13, lanes).lanes.first().recommended)
        assertEquals(Maneuver.UTURN, parsed(12, lanes).lanes.first().recommended)
    }

    @Test
    fun `a fast road is warned of at 2 km, 800 m and the turn`() {
        val fast = 100 / 3.6
        assertNull(SpeechPlan.stage(2_050.0, fast))
        assertEquals(SpeechPlan.Stage.FAR, SpeechPlan.stage(2_000.0, fast))
        assertNull(SpeechPlan.stage(1_000.0, fast))
        assertEquals(SpeechPlan.Stage.EARLY, SpeechPlan.stage(800.0, fast))
        assertEquals(SpeechPlan.Stage.NOW, SpeechPlan.stage(100.0, fast))
        // Slowing down for the exit does not take the 800 m warning away.
        assertEquals(SpeechPlan.Stage.EARLY, SpeechPlan.stage(800.0, 15.0, fast = true))
    }

    @Test
    fun `up to 80 km per hour the warnings are as before`() {
        val city = 80 / 3.6
        assertNull(SpeechPlan.stage(2_000.0, city))
        assertNull(SpeechPlan.stage(500.0, city))
        assertEquals(SpeechPlan.Stage.EARLY, SpeechPlan.stage(400.0, city))
        assertNull(SpeechPlan.stage(310.0, 10.0))
        assertEquals(SpeechPlan.Stage.EARLY, SpeechPlan.stage(300.0, 10.0))
    }

    // A straight road north with the turn about 3.3 km along it.
    private val road = Route(
        listOf(GeoPoint(13.0, 100.0), GeoPoint(13.03, 100.0), GeoPoint(13.04, 100.0)),
        listOf(RouteManeuver(Maneuver.STRAIGHT, 0), RouteManeuver(Maneuver.EXIT_LEFT, 1)), 4_450.0, 200.0
    )

    private fun RouteProgressTracker.at(metersToTurn: Double, kmh: Float) =
        update(LocationFix(GeoPoint(13.03 - metersToTurn / 111_195.0, 100.0), speedMps = kmh / 3.6f))!!

    @Test
    fun `lanes show from 2 km on a fast road, and stay while braking`() {
        val tracker = RouteProgressTracker(road)
        assertFalse(MapCamera.showsLanes(tracker.at(2_100.0, 100f), 100 / 3.6f))
        assertTrue(MapCamera.showsLanes(tracker.at(1_950.0, 100f), 100 / 3.6f))
        val braking = tracker.at(1_500.0, 50f)
        assertTrue(braking.fast)
        assertTrue(MapCamera.showsLanes(braking, 50 / 3.6f))
    }

    @Test
    fun `lanes in town show as before`() {
        val tracker = RouteProgressTracker(road)
        assertFalse(MapCamera.showsLanes(tracker.at(1_950.0, 80f), 80 / 3.6f))
        assertFalse(MapCamera.showsLanes(tracker.at(700.0, 80f), 80 / 3.6f))
        assertTrue(MapCamera.showsLanes(tracker.at(600.0, 80f), 80 / 3.6f))
        assertFalse(tracker.at(600.0, 80f).fast)
    }
}
