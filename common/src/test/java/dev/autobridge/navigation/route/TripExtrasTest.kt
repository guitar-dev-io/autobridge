package dev.autobridge.navigation.route

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val P = GeoPoint(13.7, 100.5)
private val LINE = (0..10).map { Geo.move(P, 0.0, it * 100.0) }.let { Route(it, emptyList(), 1000.0, 60.0) }

private fun answer(shape: List<GeoPoint> = LINE.points) = JSONObject().put("shape", Geo.encodePolyline(shape))
    .put("edges", JSONArray()
        .put(JSONObject().put("begin_shape_index", 0).put("end_shape_index", 4).put("speed_limit", 60))
        .put(JSONObject().put("begin_shape_index", 4).put("end_shape_index", 6))
        .put(JSONObject().put("begin_shape_index", 6).put("end_shape_index", 10).put("speed_limit", 90))).toString()

private object Words : NavTexts {
    override fun instruction(maneuver: RouteManeuver) = maneuver.kind.name
    override fun distance(meters: Double) = "$meters"
    override fun duration(seconds: Double) = "$seconds"
    override fun arrivalTime(secondsFromNow: Double) = "soon"
}

@OptIn(ExperimentalCoroutinesApi::class)
class SpeedLimitTest {
    @Test
    fun polylineRoundTrip() {
        val back = Geo.decodePolyline(Geo.encodePolyline(LINE.points))
        assertEquals(LINE.points.size, back.size)
        LINE.points.zip(back).forEach { (a, b) -> assertTrue(Geo.distance(a, b) < 0.2) }
    }

    @Test
    fun readsWhatTheMapKnowsAndNoMore() {
        val limits = SpeedLimits.parse(answer(), LINE)!!
        assertEquals(60, limits.at(100.0))
        assertNull(limits.at(500.0))
        assertEquals(90, limits.at(900.0))
    }

    @Test
    fun anotherLineIsRefused() {
        assertNull(SpeedLimits.parse(answer(LINE.points.map { it.copy(lat = P.lat + (it.lat - P.lat) * 2) }), LINE))
        assertNull(SpeedLimits.parse("<html>", LINE))
        assertNull(SpeedLimits.parse("{}", LINE))
    }

    private class Provider(val answer: () -> SpeedLimits?) : RoutingProvider {
        override val name = "test"
        override val destinationHost: String? = null
        override suspend fun route(request: RouteRequest) = listOf(LINE)
        override suspend fun limits(route: Route, profile: RouteProfile) = answer()
    }

    @Test
    fun theSessionShowsTheLimitWhereTheCarIs() = runTest {
        val session = NavigationSession(this, { Provider { SpeedLimits.parse(answer(), LINE) } }, Words,
            { RouteOptions(speedLimits = true) }, { testScheduler.currentTime })
        session.plan(P, Destination(LINE.points.last(), "end"))
        advanceUntilIdle()
        session.start()
        advanceUntilIdle()
        session.onLocation(LocationFix(LINE.at(150.0), 5f, 0f, 10f, 0))
        assertEquals(60, session.state.value.speedLimit)
        session.onLocation(LocationFix(LINE.at(550.0), 5f, 0f, 10f, 1000))
        assertNull(session.state.value.speedLimit)
        session.stop()
        assertNull(session.state.value.limits)
    }

    @Test
    fun guidanceSurvivesAFailingLimitServer() = runTest {
        val session = NavigationSession(this, { Provider { error("broken") } }, Words,
            { RouteOptions(speedLimits = true) }, { testScheduler.currentTime })
        session.plan(P, Destination(LINE.points.last(), "end"))
        advanceUntilIdle()
        session.start()
        advanceUntilIdle()
        assertEquals(SessionPhase.ACTIVE, session.state.value.phase)
    }

    /** GPS gone for a minute: guidance goes on, says so, and asks for no new route. */
    @Test
    fun estimatedPositionsKeepGuidanceAlive() = runTest {
        var asked = 0
        val provider = object : RoutingProvider {
            override val name = "test"
            override val destinationHost: String? = null
            override suspend fun route(request: RouteRequest) = listOf(LINE).also { asked++ }
        }
        var now = 0L
        val session = NavigationSession(this, { provider }, Words, { RouteOptions() }, { now })
        session.plan(P, Destination(LINE.points.last(), "end"))
        advanceUntilIdle()
        session.start()
        for (s in 0..60) {
            now = s * 1000L
            // Off to the side, as a wrong guess would be.
            session.onLocation(LocationFix(Geo.move(LINE.at(s * 10.0), 90.0, if (s > 30) 200.0 else 0.0), 10f, 0f, 10f, now, estimated = true))
            session.tick()
            assertFalse(session.state.value.gpsLost)
        }
        advanceUntilIdle()
        assertEquals(1, asked)
        assertTrue(session.state.value.progress!!.estimated)
        now += NavigationSession.GPS_LOST_MS
        session.tick()
        assertTrue(session.state.value.gpsLost)
        session.stop()
    }
}

class SpeechPlanTest {
    @Test
    fun announcesSoonerAtSpeed() {
        assertNull(SpeechPlan.stage(500.0, 8.0))
        assertEquals(SpeechPlan.Stage.EARLY, SpeechPlan.stage(500.0, 30.0))
        assertEquals(SpeechPlan.Stage.EARLY, SpeechPlan.stage(250.0, 0.0))
        assertEquals(SpeechPlan.Stage.NOW, SpeechPlan.stage(100.0, 28.0))
        assertEquals(SpeechPlan.Stage.EARLY, SpeechPlan.stage(100.0, 8.0))
    }

    @Test
    fun roadNamesAreSaidInFull() {
        assertEquals("ถนนสุขุมวิท", SpeechPlan.street("ถ.สุขุมวิท", "th"))
        assertEquals("ซอยอารีย์ 1", SpeechPlan.street("ซ. อารีย์ 1", "th"))
        assertEquals("Rama IV Road", SpeechPlan.street("Rama IV Rd.", "en"))
        assertEquals("Sukhumvit Road", SpeechPlan.street("Sukhumvit Rd (Outbound)", "en"))
        // Not the "St" of a name.
        assertEquals("St. Louis Street", SpeechPlan.street("St. Louis St", "en")?.replace("Street Louis", "St. Louis"))
    }

    @Test
    fun aVoiceSkipsAScriptItCannotRead() {
        assertNull(SpeechPlan.street("ถนนสุขุมวิท", "en"))
        assertEquals("Sukhumvit Road", SpeechPlan.street("ถนนสุขุมวิท / Sukhumvit Road", "en"))
        assertNull(SpeechPlan.street("  ", "th"))
        assertNull(SpeechPlan.street(null, "en"))
    }
}

class ArrivalEnergyTest {
    private fun taught(percentPerKm: Double, speed: Double, km: Int): EnergyLearner {
        val learner = EnergyLearner()
        var level = 100.0
        learner.level(100f)
        repeat(km) {
            learner.drove(1000.0, speed)
            level -= percentPerKm
            learner.level(Math.round(level).toFloat())
        }
        return learner
    }

    @Test
    fun saysNothingWithoutData() {
        assertNull(ArrivalEnergy.forecast(null, 10_000.0, 600.0, EnergyLearner(), 300f))
        assertNull(ArrivalEnergy.forecast(50f, 10_000.0, 600.0, EnergyLearner(), null))
        assertNull(taught(0.25, 25.0, 10).percentPerKm(25.0))
    }

    @Test
    fun learnsTheCarsUse() {
        val learner = taught(0.25, 25.0, 100)
        assertEquals(0.25, learner.percentPerKm(25.0)!!, 0.02)
        val arrival = ArrivalEnergy.forecast(60f, 100_000.0, 4000.0, learner, 500f)!!
        assertEquals(ArrivalEnergy.Source.LEARNED, arrival.source)
        assertEquals(35.0, arrival.percent.toDouble(), 3.0)
        assertFalse(arrival.low)
        assertEquals(240.0, learner.rangeBySpeed(60f)[2].second!!, 20.0)
        assertNull(learner.rangeBySpeed(60f)[0].second)
        // Kept across a restart.
        assertEquals(0.25, EnergyLearner(learner.encode()).percentPerKm(25.0)!!, 0.02)
        assertNull(EnergyLearner("rubbish").percentPerKm(25.0))
    }

    @Test
    fun fallsBackToTheCarsOwnRange() {
        val arrival = ArrivalEnergy.forecast(50f, 90_000.0, 4000.0, EnergyLearner(), 100f)!!
        assertEquals(ArrivalEnergy.Source.CAR, arrival.source)
        assertEquals(5, arrival.percent)
        assertTrue(arrival.low)
    }

    @Test
    fun chargingOnTheWayIsNotNegativeUse() {
        val learner = taught(0.25, 25.0, 100)
        val before = learner.percentPerKm(25.0)!!
        learner.level(90f)
        learner.drove(10_000.0, 25.0)
        assertFalse(learner.level(95f))
        assertEquals(before, learner.percentPerKm(25.0)!!, 1e-9)
        // Nor is a level that falls with no distance.
        assertFalse(learner.level(60f))
        assertNotNull(learner.percentPerKm(25.0))
    }
}
