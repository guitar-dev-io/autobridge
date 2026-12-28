package dev.autobridge.navigation.route

/** Which readings to believe: GPS always, the network's only while GPS has nothing to say. */
class FixChooser {
    private var lastGpsMs: Long? = null

    fun accept(fix: LocationFix): Boolean {
        if (!fix.coarse) {
            lastGpsMs = fix.timeMs
            return true
        }
        val gps = lastGpsMs
        return gps == null || fix.timeMs - gps >= NavigationSession.GPS_LOST_MS
    }

    fun reset() {
        lastGpsMs = null
    }

    companion object {
        /** A route may start from a network reading only when it is at least this close. */
        const val ORIGIN_ACCURACY_M = 200f

        fun canStartFrom(fix: LocationFix): Boolean =
            !fix.coarse || (fix.accuracyM ?: Float.MAX_VALUE) <= ORIGIN_ACCURACY_M
    }
}
