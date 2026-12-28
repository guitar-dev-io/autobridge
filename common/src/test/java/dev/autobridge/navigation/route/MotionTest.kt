package dev.autobridge.navigation.route

import dev.autobridge.navigation.Maneuver
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val A = GeoPoint(13.7000, 100.5000)

/** 2 km north, then 1 km east. */
private val ROAD = Geo.move(A, 0.0, 2000.0).let { corner ->
    val end = Geo.move(corner, 90.0, 1000.0)
    Route(listOf(A, corner, end), listOf(
        RouteManeuver(Maneuver.STRAIGHT, 0, durationSec = 100.0, distanceM = 2000.0),
        RouteManeuver(Maneuver.TURN_RIGHT, 1, durationSec = 50.0, distanceM = 1000.0),
        RouteManeuver(Maneuver.DESTINATION, 2, isArrival = true)
    ), 3000.0, 150.0)
}

private fun fix(point: GeoPoint, atMs: Long, speed: Float = 20f, bearing: Float? = 0f, accuracy: Float = 5f) =
    LocationFix(point, accuracy, bearing, speed, atMs)

class FixFilterTest {
    @Test
    fun oneWildReadingIsDropped() {
        val filter = FixFilter()
        assertNotNull(filter.filter(fix(A, 0)))
        assertNull(filter.filter(fix(Geo.move(A, 90.0, 600.0), 1000)))
        assertNotNull(filter.filter(fix(Geo.move(A, 0.0, 40.0), 2000)))
    }

    @Test
    fun aWrongPositionDoesNotHoldOn() {
        val filter = FixFilter()
        filter.filter(fix(Geo.move(A, 90.0, 5000.0), 0, speed = 0f))
        assertNull(filter.filter(fix(A, 1000, speed = 0f)))
        assertNull(filter.filter(fix(A, 2000, speed = 0f)))
        assertEquals(A, filter.filter(fix(A, 3000, speed = 0f))?.point)
    }

    @Test
    fun scatteredReadingsNeverAgree() {
        val filter = FixFilter()
        filter.filter(fix(A, 0, speed = 0f))
        for (i in 1..8) assertNull(filter.filter(fix(Geo.move(A, i * 130.0, 900.0), i * 1000L, speed = 0f)))
    }

    @Test
    fun aStandingCarDoesNotWander() {
        val filter = FixFilter()
        filter.filter(fix(A, 0, speed = 0f))
        for (i in 1..20) assertEquals(A, filter.filter(fix(Geo.move(A, i * 47.0, 5.0), i * 1000L, speed = 0.1f))!!.point)
        // Pulling away is followed at once.
        val moved = Geo.move(A, 0.0, 5.0)
        assertEquals(moved, filter.filter(fix(moved, 21_000, speed = 3f))!!.point)
    }

    @Test
    fun lateDeliveryIsDropped() {
        val filter = FixFilter()
        filter.filter(fix(A, 5000))
        assertNull(filter.filter(fix(A, 4000)))
    }

    @Test
    fun aShortOffIsNotShown() {
        val hold = FlickerHold()
        assertTrue(hold.shown(true, 0))
        assertTrue(hold.shown(false, 1000))
        assertTrue(hold.shown(true, 2000))
        assertTrue(hold.shown(false, 3000))
        assertFalse(hold.shown(false, 6000))
    }
}

class DeadReckonerTest {
    @Test
    fun silentWhileGpsAnswers() {
        val reckoner = DeadReckoner()
        assertNull(reckoner.estimate(0))
        reckoner.onFix(fix(A, 0))
        assertNull(reckoner.estimate(1500))
        assertNotNull(reckoner.estimate(3000))
    }

    /** A bend inside the tunnel, driven at a varying speed that only the car reports. */
    @Test
    fun followsTheRouteThroughATunnel() {
        val reckoner = DeadReckoner()
        val start = 1500.0
        reckoner.onFix(fix(ROAD.at(start), 0))
        reckoner.follow(ROAD, start, 0)
        var along = start
        for (s in 1..60) {
            val speed = if (s % 20 < 10) 20.0 else 10.0
            along += speed
            reckoner.onCarSpeed(speed.toFloat(), s * 1000L)
            val at = reckoner.estimate(s * 1000L) ?: continue
            assertTrue(at.estimated)
            assertTrue("$s s: ${Geo.distance(at.point, ROAD.at(along))} m off", Geo.distance(at.point, ROAD.at(along)) < 60)
        }
        val last = reckoner.estimate(60_000)!!
        assertEquals(90f, last.bearingDeg!!, 1f)
        assertTrue(last.accuracyM!! > 20)
    }

    /** Without the car's speed, a phone that feels nothing is believed only if it has felt the car drive. */
    @Test
    fun aPhoneThatNeverFeltTheCarCannotStopIt() {
        for (feels in listOf(false, true)) {
            val reckoner = DeadReckoner()
            for (s in 0..15) {
                reckoner.onStill(!feels)
                reckoner.onFix(fix(ROAD.at(s * 15.0), s * 1000L).copy(speedMps = 15f))
            }
            reckoner.follow(ROAD, 225.0, 15_000)
            reckoner.onStill(true)
            assertEquals(if (feels) 0f else 15f, reckoner.estimate(18_000)!!.speedMps!!, 0.1f)
        }
    }

    @Test
    fun standsWhenTheCarStands() {
        val reckoner = DeadReckoner()
        reckoner.onFix(fix(ROAD.at(100.0), 0))
        reckoner.follow(ROAD, 100.0, 0)
        reckoner.onCarSpeed(0f, 2500)
        val first = reckoner.estimate(3000)!!.point
        for (s in 4..100) {
            reckoner.onCarSpeed(0f, s * 1000L)
            assertEquals(first, reckoner.estimate(s * 1000L)!!.point)
        }
    }

    @Test
    fun coastsOnlyBrieflyWithoutTheCarsSpeed() {
        val reckoner = DeadReckoner()
        reckoner.onFix(fix(ROAD.at(100.0), 0))
        reckoner.follow(ROAD, 100.0, 0)
        assertEquals(200.0, Geo.distance(ROAD.at(100.0), reckoner.estimate(10_000)!!.point), 1.0)
        assertNull(reckoner.estimate(13_000))
    }

    @Test
    fun givesUpAfterThreeMinutes() {
        val reckoner = DeadReckoner()
        reckoner.onFix(fix(A, 0))
        reckoner.follow(ROAD, 0.0, 0)
        reckoner.onCarSpeed(1f, 179_000)
        assertNotNull(reckoner.estimate(179_000))
        reckoner.onCarSpeed(1f, 181_000)
        assertNull(reckoner.estimate(181_000))
    }

    @Test
    fun theGyroscopeTurnsItOffRoute() {
        val reckoner = DeadReckoner()
        reckoner.onFix(fix(A, 0, speed = 10f))
        for (t in 0..9000L step 100) {
            reckoner.onYaw(10.0, t)
            reckoner.onCarSpeed(10f, t)
        }
        assertEquals(90f, reckoner.estimate(9000)!!.bearingDeg!!, 2f)
    }

    /** Mounted loosely, the phone turns by itself: GPS shows it wrong and it is no longer believed. */
    @Test
    fun aGyroscopeThatDisagreesWithGpsIsIgnored() {
        val reckoner = DeadReckoner()
        var t = 0L
        for (s in 0..12) {
            reckoner.onFix(fix(Geo.move(A, 0.0, s * 10.0), s * 1000L, speed = 10f))
            repeat(10) {
                reckoner.onYaw(if (s in 3..8) 20.0 else 0.0, t)
                t += 100
            }
        }
        assertEquals(false, reckoner.yawTrusted)
    }

    @Test
    fun vagueOrNetworkPositionsAreNoStart() {
        val reckoner = DeadReckoner()
        reckoner.onFix(fix(A, 0, accuracy = 200f))
        assertNull(reckoner.estimate(5000))
        reckoner.reset()
        reckoner.onFix(fix(A, 0).copy(coarse = true))
        assertNull(reckoner.estimate(5000))
    }
}

class MotionSmootherTest {
    private fun state(along: Double, atMs: Long, speed: Float) = SessionState(SessionPhase.ACTIVE, routes = listOf(ROAD),
        progress = RouteProgressTracker(ROAD).update(fix(ROAD.at(along), atMs, speed, ROAD.bearingAt(along).toFloat())))

    /** Alternating errors of a few metres, delivered late, at 30 frames a second round a corner. */
    @Test
    fun drivesForwardEvenlyThroughNoise() {
        val smoother = MotionSmoother()
        val speed = 15.0
        var frames = 0
        var last: GeoPoint? = null
        var lastAlong = 0.0
        for (ms in 0..160_000L step 33) {
            val second = ms / 1000
            if (ms % 1000 < 33) smoother.aim(state((second * speed + if (second % 2 == 0L) 4 else -4).coerceAtLeast(0.0), second * 1000 - 300, 15f), null, ms)
            val point = smoother.frame(ms)!!.point
            val along = RouteSnapper.match(fix(point, ms, 0f, null), ROAD, 0).alongM
            if (ms > 3000) {
                assertTrue("backwards at $ms", along >= lastAlong - 0.01)
                // Half a metre a frame is the true speed.
                assertTrue("jump at $ms", Geo.distance(last!!, point) < 1.1)
                assertTrue("late at $ms: $along", abs(along - (ms + 300) / 1000.0 * speed) < 12)
                frames++
            }
            last = point
            lastAlong = along
        }
        assertTrue(frames > 4000)
    }

    @Test
    fun freeDrivingIsSmoothToo() {
        val smoother = MotionSmoother()
        var last: GeoPoint? = null
        for (ms in 0..60_000L step 33) {
            val s = ms / 1000
            if (ms % 1000 < 33) smoother.aim(SessionState(), fix(Geo.move(Geo.move(A, 0.0, s * 20.0), 90.0, if (s % 2 == 0L) 3.0 else -3.0), s * 1000), ms)
            val point = smoother.frame(ms)!!.point
            if (ms > 2000) {
                assertTrue(point.lat >= last!!.lat)
                assertTrue(Geo.distance(last!!, point) < 1.4)
            }
            last = point
        }
    }

    @Test
    fun keepsItsHeadingAtALight() {
        val smoother = MotionSmoother()
        smoother.aim(SessionState(), fix(A, 0, 10f, 45f), 0)
        smoother.frame(0)
        smoother.aim(SessionState(), fix(A, 1000, 0f, null), 1000)
        var pose: VehiclePose? = null
        for (ms in 1000..6000L step 33) pose = smoother.frame(ms)
        assertEquals(45f, pose!!.bearingDeg!!, 0.1f)
        assertTrue("nothing left to draw", smoother.settled)
    }

    @Test
    fun turnsTheShortWayRound() {
        val smoother = MotionSmoother()
        smoother.aim(SessionState(), fix(A, 0, 10f, 350f), 0)
        smoother.frame(0)
        smoother.aim(SessionState(), fix(Geo.move(A, 0.0, 10.0), 1000, 10f, 10f), 1000)
        for (ms in 1000..2500L step 33) {
            val bearing = smoother.frame(ms)!!.bearingDeg!!
            assertTrue("$bearing", bearing >= 349 || bearing <= 11)
        }
    }

    @Test
    fun aFarJumpIsTakenAtOnce() {
        val smoother = MotionSmoother()
        smoother.aim(SessionState(), fix(A, 0, 0f), 0)
        smoother.frame(0)
        val far = Geo.move(A, 90.0, 5000.0)
        smoother.aim(SessionState(), fix(far, 1000, 0f), 1000)
        assertEquals(0.0, Geo.distance(far, smoother.frame(1033)!!.point), 0.5)
    }

    @Test
    fun aNewRouteDoesNotJump() {
        val smoother = MotionSmoother()
        smoother.aim(SessionState(), fix(Geo.move(A, 90.0, 12.0), 0, 10f), 0)
        val before = smoother.frame(0)!!.point
        smoother.aim(state(2.0, 100, 10f), null, 100)
        assertTrue(Geo.distance(before, smoother.frame(133)!!.point) < 3)
    }

    @Test
    fun doesNotRunOnWithoutPositions() {
        val smoother = MotionSmoother()
        smoother.aim(state(0.0, 0, 20f), null, 0)
        var pose: VehiclePose? = null
        for (ms in 0..20_000L step 100) pose = smoother.frame(ms)
        assertEquals(50.0, Geo.distance(A, pose!!.point), 2.0)
        assertTrue(smoother.settled)
    }
}

class SmartMatchingTest {
    /** Out and back on two carriageways 14 m apart. */
    private val both = listOf(A, Geo.move(A, 0.0, 1000.0), Geo.move(Geo.move(A, 0.0, 1000.0), 90.0, 14.0), Geo.move(A, 90.0, 14.0))
        .let { Route(it, emptyList(), 2014.0, 200.0) }

    @Test
    fun theHeadingPicksTheCarriageway() {
        // Between the two, a little nearer the wrong one.
        val between = Geo.move(Geo.move(A, 0.0, 500.0), 90.0, 8.0)
        assertEquals(0, RouteSnapper.match(fix(between, 0, 15f, 0f), both, 0).segment)
        assertEquals(2, RouteSnapper.match(fix(between, 0, 15f, 180f), both, 0).segment)
        assertEquals(2, RouteSnapper.match(fix(between, 0, 0f, null), both, 0).segment)
    }

    @Test
    fun anEstimateNeitherArrivesNorCountsAsMeasured() {
        val tracker = RouteProgressTracker(ROAD)
        val end = fix(ROAD.points.last(), 0, 5f, 90f)
        val reckoned = tracker.update(end.copy(estimated = true))!!
        assertFalse(reckoned.arrived)
        assertTrue(reckoned.estimated)
        assertTrue(tracker.update(end)!!.arrived)
    }
}

class CameraPlanTest {
    @Test
    fun widerWithSpeedAndCloserAtATurn() {
        val zooms = listOf(0.0, 5.0, 10.0, 18.0, 25.0, 35.0).map { CameraPlan.zoom(it, null) }
        assertEquals(zooms.sortedDescending(), zooms)
        assertTrue(CameraPlan.zoom(25.0, 90.0) > CameraPlan.zoom(25.0, 300.0))
        assertEquals(CameraPlan.zoom(25.0, null), CameraPlan.zoom(25.0, 2000.0), 1e-9)
        assertTrue(CameraPlan.tilt(true, 15.0, 50.0) < CameraPlan.tilt(true, 15.0, 900.0))
    }

    @Test
    fun neverStepsSuddenly() {
        for (d in 1..1000) assertTrue(abs(CameraPlan.zoom(20.0, d.toDouble()) - CameraPlan.zoom(20.0, d + 1.0)) < 0.05)
        for (s in 0..400) assertTrue(abs(CameraPlan.zoom(s / 10.0, null) - CameraPlan.zoom(s / 10.0 + 0.1, null)) < 0.05)
    }
}
