package dev.autobridge.navigation.route

/**
 * The posted limits along one [route], as far as they have been asked for. Zero is a stretch whose
 * limit the road data does not say: nothing is shown there, and nothing is guessed.
 */
class SpeedLimits(val route: Route, private val kmh: IntArray, val knownUntil: Int) {
    fun at(segment: Int): Int? = kmh.getOrNull(segment)?.takeIf { it > 0 }

    /** These with the segments from [knownUntil] on filled from [more]. */
    fun plus(more: IntArray): SpeedLimits {
        val all = kmh.copyOf(maxOf(kmh.size, knownUntil + more.size))
        more.copyInto(all, knownUntil)
        return SpeedLimits(route, all, knownUntil + more.size)
    }

    companion object {
        /** One request covers no more than this: a server refuses very long shapes. */
        const val STRETCH_M = 80_000.0
        const val STRETCH_POINTS = 6_000

        fun none(route: Route) = SpeedLimits(route, IntArray(0), 0)

        /** The last point of the stretch starting at point [from]. */
        fun stretchEnd(route: Route, from: Int): Int {
            var end = from
            while (end < route.points.size - 1 && end - from < STRETCH_POINTS &&
                route.cumulativeM[end] - route.cumulativeM[from] < STRETCH_M) end++
            return end
        }
    }
}
