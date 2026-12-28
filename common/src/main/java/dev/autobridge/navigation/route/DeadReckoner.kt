package dev.autobridge.navigation.route

import kotlin.math.abs

/**
 * Where the car probably is while GPS is silent, as in a tunnel: the last GPS position carried on
 * by the speed, along the planned route when it was on one, otherwise in the direction it was
 * heading, turned by the phone's gyroscope. Every input but GPS is optional, and what it returns is
 * marked [LocationFix.estimated].
 *
 * Without a speed from the car it only coasts for a few seconds: guessing longer would show a car
 * driving through a tunnel it is standing in. Not thread safe.
 */
class DeadReckoner {
    private var gps: LocationFix? = null

    // The car's own speed, and how it compares with GPS: a speedometer reads a little high.
    private var carMps = 0f
    private var carAtMs: Long? = null
    private var factor = 1.0
    private var still = false

    /** Positions in a row at speed during which the phone did feel the car move. */
    private var felt = 0

    // The gyroscope: turned degrees since the last GPS position, and whether it has proved right.
    private var yawAtMs: Long? = null
    private var yawBias = 0.0
    private var turned = 0.0
    private var gpsTurn = 0.0
    private var gyroTurn = 0.0

    /** Null until a real turn has been compared with GPS. */
    var yawTrusted: Boolean? = null
        private set

    private var route: Route? = null
    private var routeAlongM = 0.0
    private var routeAtMs = 0L

    private var run: Run? = null

    private class Run(var point: GeoPoint, var along: Double?, val startBearing: Double?, var atMs: Long) {
        var travelledM = 0.0
        var partedMs = 0L
    }

    fun onFix(fix: LocationFix) {
        if (fix.coarse || fix.estimated) return
        compare(fix)
        gps = fix
        run = null
        turned = 0.0
    }

    /** The car's own speed, from Android Auto or an OBD adapter. */
    fun onCarSpeed(mps: Float, atMs: Long) {
        carMps = mps.coerceAtLeast(0f)
        carAtMs = atMs
    }

    /**
     * The phone neither shakes nor turns, as in a standing car. Only used while there is no car
     * speed, and only where the phone has shaken while GPS saw the car drive: on a soft mount or a
     * smooth road it may not, and a moving car would be shown standing.
     */
    fun onStill(value: Boolean) {
        still = value
    }

    /** Turn rate about the vertical, clockwise as seen from above, in degrees per second. */
    fun onYaw(degPerSec: Double, atMs: Long) {
        val before = yawAtMs
        yawAtMs = atMs
        if (before == null || atMs <= before || atMs - before > YAW_GAP_MS) return
        val standing = carAtMs?.let { atMs - it <= CAR_FRESH_MS && carMps < 0.1f } ?: ((gps?.speedMps ?: 1f) < 0.3f)
        // A gyroscope at rest still reports a small turn, which adds up over a tunnel.
        if (standing && abs(degPerSec) < 3) yawBias += (degPerSec - yawBias) * 0.02
        turned += (degPerSec - yawBias) * (atMs - before) / 1000.0
    }

    /** The route being followed and how far along it the last position was; null when off it. */
    fun follow(next: Route?, alongM: Double = 0.0, atMs: Long = 0L) {
        route = next
        routeAlongM = alongM
        routeAtMs = atMs
    }

    fun reset() {
        gps = null
        carAtMs = null
        yawAtMs = null
        run = null
        turned = 0.0
        gpsTurn = 0.0
        gyroTurn = 0.0
        route = null
        still = false
        felt = 0
    }

    /** The position now, or null while GPS answers and once there is nothing left to reckon with. */
    fun estimate(nowMs: Long): LocationFix? {
        val from = gps ?: return null
        val silent = nowMs - from.timeMs
        if (silent < SILENT_MS || silent > LONGEST_MS || (from.accuracyM ?: 0f) > VAGUE_M) return null
        val speed = speed(nowMs, silent) ?: return null

        val now = run ?: Run(
            from.point,
            routeAlongM.takeIf { route != null && abs(routeAtMs - from.timeMs) <= SILENT_MS },
            from.bearingDeg?.toDouble()?.takeIf { (from.speedMps ?: 0f) >= MOVING_MPS },
            from.timeMs
        ).also { run = it }
        val step = speed * (nowMs - now.atMs).coerceAtLeast(0L) / 1000.0
        val elapsed = (nowMs - now.atMs).coerceAtLeast(0L)
        now.atMs = nowMs
        now.travelledM += step

        val line = route
        val along = now.along
        if (line != null && along != null) {
            val next = (along + step).coerceAtMost(line.cumulativeM.last())
            now.along = next
            now.point = line.at(next)
            val bearing = line.bearingAt(next)
            if (parted(now, line, bearing, speed, elapsed)) {
                now.along = null
            } else {
                return LocationFix(now.point, (10 + now.travelledM * 0.03).toFloat(), bearing.toFloat(), speed.toFloat(), nowMs, estimated = true)
            }
        }

        val gyro = yawTrusted != false && yawAtMs?.let { nowMs - it <= YAW_GAP_MS } == true
        if (speed >= MOVING_MPS && silent > if (gyro) FREE_MS else COAST_MS) return null
        val bearing = now.startBearing?.let { Geo.wrap(it + if (gyro) turned else 0.0) }
        if (bearing != null) now.point = Geo.move(now.point, bearing, step)
        else if (speed >= MOVING_MPS) return null
        return LocationFix(now.point, (10 + now.travelledM * 0.12).toFloat(), bearing?.toFloat(), speed.toFloat(), nowMs, estimated = true)
    }

    private fun speed(nowMs: Long, silent: Long): Double? {
        if (carAtMs?.let { nowMs - it <= CAR_FRESH_MS } == true) return carMps * factor
        if (silent > COAST_MS) return null
        return if (still && felt >= FELT_ENOUGH) 0.0 else gps?.speedMps?.toDouble()
    }

    /** True once a gyroscope that has proved right has said for a while that the car took another way. */
    private fun parted(run: Run, line: Route, bearing: Double, speed: Double, elapsed: Long): Boolean {
        val start = run.startBearing ?: return false
        if (yawTrusted != true || speed < 3.0 || yawAtMs == null) return false
        val off = abs(Geo.turn(Geo.wrap(start + turned), bearing))
        run.partedMs = if (off > PARTED_DEG) run.partedMs + elapsed else 0L
        return run.partedMs >= PARTED_MS
    }

    /** Learns the speedometer's error and checks the gyroscope, both against good GPS. */
    private fun compare(fix: LocationFix) {
        val gpsSpeed = fix.speedMps ?: return
        if (gpsSpeed > 4f) felt = if (still) 0 else felt + 1
        val car = carAtMs?.takeIf { abs(fix.timeMs - it) <= 1_000L }
        if (car != null && gpsSpeed > 8f && carMps > 8f && (fix.accuracyM ?: 99f) <= 15f) {
            factor = (factor + ((gpsSpeed / carMps) - factor) * 0.05).coerceIn(0.85, 1.1)
        }
        val before = gps
        val from = before?.bearingDeg
        val to = fix.bearingDeg
        if (yawAtMs == null || before == null || from == null || to == null || gpsSpeed < 4f || fix.timeMs - before.timeMs > SILENT_MS) {
            gpsTurn = 0.0
            gyroTurn = 0.0
            return
        }
        val byGps = Geo.turn(from.toDouble(), to.toDouble())
        gpsTurn += byGps
        gyroTurn += turned
        // GPS sees a turn later than the gyroscope, so they are compared once both are straight again.
        if (abs(byGps) < 3 && abs(turned) < 3) {
            if (abs(gpsTurn) >= 30 || abs(gyroTurn) >= 30) {
                yawTrusted = abs(gpsTurn - gyroTurn) <= 10 + 0.35 * abs(gpsTurn)
            }
            gpsTurn = 0.0
            gyroTurn = 0.0
        }
    }

    companion object {
        /** GPS reports once a second; this long without one is an outage. */
        const val SILENT_MS = 2_500L
        /** The longest stretch the car's own speed carries. */
        const val LONGEST_MS = 180_000L
        /** The longest without the car's speed, or straight on without a route or gyroscope. */
        const val COAST_MS = 12_000L
        private const val FELT_ENOUGH = 10
        private const val FREE_MS = 60_000L
        private const val CAR_FRESH_MS = 2_500L
        private const val YAW_GAP_MS = 500L
        private const val MOVING_MPS = 1.5f
        private const val VAGUE_M = 60f
        private const val PARTED_DEG = 50.0
        private const val PARTED_MS = 4_000L
    }
}
