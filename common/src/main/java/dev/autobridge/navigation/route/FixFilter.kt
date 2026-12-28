package dev.autobridge.navigation.route

/**
 * Keeps single wild readings and the wander of a standing car off the map. A place the car could
 * not have reached is believed only once several readings in a row agree on it, so a wrong position
 * can never hold on for longer than that either.
 */
class FixFilter {
    private var last: LocationFix? = null
    private var doubt: LocationFix? = null
    private var doubts = 0

    /** What to show for [fix], or null to wait for the next. [estimate] is where the car was reckoned to be meanwhile. */
    fun filter(fix: LocationFix, estimate: LocationFix? = null): LocationFix? {
        if (fix.coarse) return fix
        val before = last ?: return keep(fix)
        // Delivered out of order, as batched readings can be.
        if (fix.timeMs < before.timeMs) return null
        val from = estimate ?: before
        if (reachable(from, fix)) return keep(settle(before, fix, estimate))
        doubts = if (doubt?.let { reachable(it, fix) } == true) doubts + 1 else 1
        doubt = fix
        return if (doubts >= AGREEING) keep(fix) else null
    }

    fun reset() {
        last = null
        doubt = null
        doubts = 0
    }

    private fun keep(fix: LocationFix): LocationFix {
        last = fix
        doubt = null
        doubts = 0
        return fix
    }

    /** A standing car stays where it stopped until the reading has really left that spot. */
    private fun settle(before: LocationFix, fix: LocationFix, estimate: LocationFix?): LocationFix {
        val standing = estimate == null && (fix.speedMps ?: return fix) < STANDING_MPS && (before.speedMps ?: return fix) < STANDING_MPS
        if (!standing) return fix
        val wander = (fix.accuracyM ?: 0f).toDouble().coerceIn(WANDER_MIN_M, WANDER_MAX_M)
        return if (Geo.distance(before.point, fix.point) <= wander) fix.copy(point = before.point) else fix
    }

    private fun reachable(from: LocationFix, to: LocationFix): Boolean {
        val seconds = (to.timeMs - from.timeMs).coerceAtLeast(0L) / 1000.0
        val known = maxOf(from.speedMps ?: -1f, to.speedMps ?: -1f)
        val speed = if (known < 0) FASTEST_MPS else known + MARGIN_MPS
        val vague = 2.0 * ((from.accuracyM ?: 0f) + (to.accuracyM ?: 0f))
        return Geo.distance(from.point, to.point) <= speed * seconds + SLACK_M + vague
    }

    private companion object {
        const val AGREEING = 3
        const val STANDING_MPS = 0.5f
        const val WANDER_MIN_M = 6.0
        const val WANDER_MAX_M = 20.0
        const val FASTEST_MPS = 70f
        const val MARGIN_MPS = 15f
        const val SLACK_M = 40.0
    }
}

/** Reports "off" only once it has lasted: some systems switch location off and on again within a second or two. */
class FlickerHold(private val holdMs: Long = 3_000L) {
    private var offSince: Long? = null

    fun shown(on: Boolean, now: Long): Boolean {
        if (on) {
            offSince = null
            return true
        }
        val since = offSince ?: now.also { offSince = it }
        return now - since < holdMs
    }
}
