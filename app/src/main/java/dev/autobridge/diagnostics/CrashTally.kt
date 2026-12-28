package dev.autobridge.diagnostics

/**
 * Which optional feature a crash came from, and when one has crashed often enough to be left out.
 * Pure, so the rules are unit tests; [FeatureGuard] stores the result.
 */
internal object CrashTally {
    const val LIMIT = 2
    const val WINDOW_MS = 10 * 60_000L

    /** The first owner met going down each stack, the root cause's first: the code nearest the fault. */
    fun <T> owner(error: Throwable, owners: Map<T, List<String>>): T? {
        val chain = generateSequence(error) { it.cause }.take(8).toList().asReversed()
        for (cause in chain) for (frame in cause.stackTrace) {
            owners.entries.firstOrNull { (_, prefixes) -> prefixes.any { frame.className.startsWith(it) } }?.let { return it.key }
        }
        return null
    }

    /** [times] with a crash at [now] added and the ones too old to count left out. */
    fun record(times: List<Long>, now: Long): List<Long> =
        (times.filter { now - it in 0..WINDOW_MS } + now).takeLast(LIMIT)

    fun tooMany(times: List<Long>): Boolean = times.size >= LIMIT
}
