package dev.autobridge.navigation.route

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/** The vehicle as one frame of the map shows it. */
data class VehiclePose(val point: GeoPoint, val bearingDeg: Float?, val estimated: Boolean)

/**
 * Turns a position a second into one a frame. Each position is carried forward by its age, so the
 * vehicle is drawn where it is and not where it was measured; what the next position corrects is
 * worked off over the following frames. While the car moves, the vehicle never slides backwards.
 *
 * All times are the caller's own clock, the one [LocationFix.timeMs] is on. Not thread safe.
 */
class MotionSmoother {
    private class Base(
        val route: Route?, val alongM: Double, val point: GeoPoint, val bearing: Double?,
        val speed: Double, val accel: Double, val timeMs: Long, val estimated: Boolean
    )

    private var base: Base? = null
    private var frameMs = 0L
    private var shown: GeoPoint? = null
    private var shownAlong = 0.0
    private var heading: Double? = null

    /** How far the drawn vehicle is ahead of the reckoned one along the route. */
    private var lead = 0.0
    // And off to the north and east of it.
    private var north = 0.0
    private var east = 0.0

    /** True when the next frame would look like the last one, until the next [aim]. */
    var settled = true
        private set

    /** How far along the route the vehicle was last drawn; null off a route. */
    val alongM: Double? get() = shownAlong.takeIf { base?.route != null && shown != null }

    fun reset() {
        base = null
        shown = null
        heading = null
        lead = 0.0
        north = 0.0
        east = 0.0
        settled = true
    }

    /** Takes the newest position. The same one again changes nothing. */
    fun aim(state: SessionState, fix: LocationFix?, nowMs: Long) {
        val progress = state.progress.takeIf { state.guiding }
        val route = state.route.takeIf { progress != null && !progress.offRoute }
        val point = progress?.position ?: fix?.point ?: return reset()
        val timeMs = progress?.timeMs ?: fix!!.timeMs
        val before = base
        if (before != null && before.timeMs == timeMs && before.route === route && before.point == point) return
        val speed = (if (progress != null) progress.speedMps else fix?.speedMps ?: 0f).toDouble()
        val gap = if (before == null) 0.0 else (timeMs - before.timeMs) / 1000.0
        val accel = if (before != null && gap in 0.2..2.5) ((speed - before.speed) / gap).coerceIn(-4.0, 2.0) else 0.0
        val next = Base(
            route, progress?.traveledM ?: 0.0, point,
            (if (progress != null) progress.bearingDeg else fix?.bearingDeg?.takeIf { speed >= MOVING_MPS })?.toDouble(),
            speed, accel, timeMs, progress?.estimated ?: (fix?.estimated == true)
        )
        base = next
        if (settled) frameMs = nowMs
        val seen = shown
        // Compared at the frame that [seen] was drawn in, or this frame's own step would count twice.
        val (at, along) = reckon(next, frameMs)
        if (seen == null || Geo.distance(seen, at) > SNAP_M) {
            lead = 0.0
            north = 0.0
            east = 0.0
            if (seen != null) heading = null
        } else if (route != null && before?.route === route) {
            lead = shownAlong - along
        } else {
            lead = 0.0
            north = (seen.lat - at.lat) * METERS_PER_DEGREE
            east = (seen.lon - at.lon) * METERS_PER_DEGREE * cos(Math.toRadians(at.lat))
        }
        settled = false
    }

    fun frame(nowMs: Long): VehiclePose? {
        val from = base ?: return null
        val dt = ((nowMs - frameMs) / 1000.0).coerceIn(0.0, 1.0)
        frameMs = nowMs
        val (at, along) = reckon(from, nowMs)
        val part = 1 - exp(-dt / CORRECT_S)
        // Falling back is done by driving slower, never by reversing.
        val slowest = from.speed * dt * 0.8

        val target: Double?
        var point: GeoPoint
        if (from.route != null) {
            lead = ease(lead, part, slowest, from.speed)
            shownAlong = (along + lead).coerceIn(0.0, from.route.cumulativeM.last())
            point = from.route.at(shownAlong)
            target = from.route.bearingAt(shownAlong)
            north -= north * part
            east -= east * part
        } else {
            point = at
            target = from.bearing
            val angle = Math.toRadians(target ?: heading ?: 0.0)
            val ahead = ease(north * cos(angle) + east * sin(angle), part, slowest, from.speed)
            val aside = (-north * sin(angle) + east * cos(angle)) * (1 - part)
            north = ahead * cos(angle) - aside * sin(angle)
            east = ahead * sin(angle) + aside * cos(angle)
        }
        if (north != 0.0 || east != 0.0) {
            point = GeoPoint(point.lat + north / METERS_PER_DEGREE,
                point.lon + east / (METERS_PER_DEGREE * cos(Math.toRadians(point.lat))))
        }
        val was = heading
        // Standing still, GPS has no direction to give: the last one is kept.
        val turn = if (was != null && target != null) Geo.turn(was, target) else 0.0
        heading = if (was == null || target == null) target ?: was else Geo.wrap(was + turn * (1 - exp(-dt / TURN_S)))

        val before = shown
        shown = point
        val still = from.speed < STANDING_MPS || nowMs - from.timeMs > AHEAD_MS
        settled = still && before != null && Geo.distance(before, point) < 0.05 && abs(turn) < 0.5
        return VehiclePose(point, heading?.toFloat(), from.estimated)
    }

    private fun ease(ahead: Double, part: Double, slowest: Double, speed: Double): Double = when {
        ahead <= 0 || ahead > FAR_M -> ahead * (1 - part)
        // Stopped a little early or late: nobody sees it, and everybody sees it being put right.
        speed < STANDING_MPS -> if (ahead <= PARKED_M) ahead else ahead * (1 - part)
        else -> ahead - minOf(ahead * part, slowest)
    }

    /** Where [from] has got to by [nowMs], and how far along the route that is. */
    private fun reckon(from: Base, nowMs: Long): Pair<GeoPoint, Double> {
        val age = (nowMs - from.timeMs).coerceIn(-BEFORE_MS, AHEAD_MS) / 1000.0
        // A braking car stops; it does not reverse.
        val moving = if (from.accel < 0) minOf(age, from.speed / -from.accel) else age
        val gone = if (from.speed < STANDING_MPS) 0.0 else from.speed * moving + from.accel * moving * moving / 2
        if (from.route != null) {
            val along = (from.alongM + gone).coerceIn(0.0, from.route.cumulativeM.last())
            return from.route.at(along) to along
        }
        return (if (from.bearing == null || gone == 0.0) from.point else Geo.move(from.point, from.bearing, gone)) to 0.0
    }

    private companion object {
        const val METERS_PER_DEGREE = 111_195.0
        /** The oldest a position may get and still be carried forward. */
        const val AHEAD_MS = 2_500L
        /** A position can be a little newer than the last frame. */
        const val BEFORE_MS = 200L
        const val CORRECT_S = 0.6
        const val TURN_S = 0.3
        const val SNAP_M = 200.0
        const val FAR_M = 60.0
        const val PARKED_M = 8.0
        const val MOVING_MPS = 1.5f
        const val STANDING_MPS = 0.5
    }
}
