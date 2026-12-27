package dev.autobridge.navigation.route

/** Keeps rerouting from hammering a server: a minimum gap, growing while requests fail. */
class RerouteManager(private val minGapMs: Long = 15_000L, private val maxGapMs: Long = 120_000L) {
    private var lastMs: Long? = null
    private var failures = 0

    /** [local]: the phone calculates, so there is no server to spare. */
    fun mayRequest(now: Long, local: Boolean = false): Boolean {
        val last = lastMs ?: return true
        val gap = ((if (local) minGapMs / 3 else minGapMs) shl failures.coerceAtMost(4)).coerceAtMost(maxGapMs)
        return now - last >= gap
    }

    fun onRequest(now: Long) { lastMs = now }
    fun onSuccess() { failures = 0 }
    fun onFailure() { failures++ }

    fun reset() {
        lastMs = null
        failures = 0
    }
}
