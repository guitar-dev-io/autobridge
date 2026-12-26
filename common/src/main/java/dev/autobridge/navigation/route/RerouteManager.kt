package dev.autobridge.navigation.route

/** Keeps rerouting from hammering a server: a minimum gap, growing while requests fail. */
class RerouteManager(private val minGapMs: Long = 15_000L, private val maxGapMs: Long = 120_000L) {
    private var lastMs: Long? = null
    private var failures = 0

    fun mayRequest(now: Long): Boolean {
        val last = lastMs ?: return true
        val gap = (minGapMs shl failures.coerceAtMost(4)).coerceAtMost(maxGapMs)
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
