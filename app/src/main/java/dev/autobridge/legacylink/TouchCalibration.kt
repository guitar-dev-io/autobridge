package dev.autobridge.legacylink

import kotlin.math.abs

/**
 * Maps where a touch device says a finger is to where it is on the legacy screen, both as fractions
 * of the width and height (0..1), so one calibration survives a resolution change:
 * `x' = a*x + b*y + c`, `y' = d*x + e*y + f`. An affine map covers offset, scale, mirroring,
 * quarter turns and a slightly skewed panel.
 */
data class TouchCalibration(
    val a: Float = 1f, val b: Float = 0f, val c: Float = 0f,
    val d: Float = 0f, val e: Float = 1f, val f: Float = 0f,
) {
    fun map(x: Float, y: Float): Pair<Float, Float> = (a * x + b * y + c) to (d * x + e * y + f)

    fun encode(): String = listOf(a, b, c, d, e, f).joinToString(",")

    /** This calibration applied after turning the raw point by [quarterTurns] clockwise. */
    fun rotated(quarterTurns: Int): TouchCalibration {
        val turn = rotation(quarterTurns)
        return TouchCalibration(
            a * turn.a + b * turn.d, a * turn.b + b * turn.e, a * turn.c + b * turn.f + c,
            d * turn.a + e * turn.d, d * turn.b + e * turn.e, d * turn.c + e * turn.f + f,
        )
    }

    companion object {
        val IDENTITY = TouchCalibration()

        /** Where the three crosses are drawn: far apart and not in a line. */
        val TARGETS = listOf(0.1f to 0.1f, 0.9f to 0.1f, 0.5f to 0.9f)

        fun rotation(quarterTurns: Int): TouchCalibration = when (Math.floorMod(quarterTurns, 4)) {
            1 -> TouchCalibration(0f, -1f, 1f, 1f, 0f, 0f)
            2 -> TouchCalibration(-1f, 0f, 1f, 0f, -1f, 1f)
            3 -> TouchCalibration(0f, 1f, 0f, -1f, 0f, 1f)
            else -> IDENTITY
        }

        fun decode(text: String?): TouchCalibration {
            val v = text?.split(',')?.map { it.toFloatOrNull() } ?: return IDENTITY
            if (v.size != 6 || v.any { it == null || !it.isFinite() }) return IDENTITY
            return TouchCalibration(v[0]!!, v[1]!!, v[2]!!, v[3]!!, v[4]!!, v[5]!!)
        }

        /**
         * The map that puts each of the three [touched] points on its [targets] point, or null when
         * the taps are too close to a straight line to mean anything (a missed or repeated tap).
         */
        fun solve(touched: List<Pair<Float, Float>>, targets: List<Pair<Float, Float>> = TARGETS): TouchCalibration? {
            if (touched.size != 3 || targets.size != 3) return null
            val (p0, p1, p2) = touched
            val det = (p1.first - p0.first) * (p2.second - p0.second) - (p2.first - p0.first) * (p1.second - p0.second)
            if (abs(det) < 0.05f) return null
            fun row(t0: Float, t1: Float, t2: Float): Triple<Float, Float, Float> {
                val a = ((t1 - t0) * (p2.second - p0.second) - (t2 - t0) * (p1.second - p0.second)) / det
                val b = ((t2 - t0) * (p1.first - p0.first) - (t1 - t0) * (p2.first - p0.first)) / det
                return Triple(a, b, t0 - a * p0.first - b * p0.second)
            }
            val x = row(targets[0].first, targets[1].first, targets[2].first)
            val y = row(targets[0].second, targets[1].second, targets[2].second)
            return TouchCalibration(x.first, x.second, x.third, y.first, y.second, y.third)
        }
    }
}
