package dev.autobridge.duoscreen.chrome

/**
 * How strongly each pane is marked as the active one while the mark moves between them: the new
 * pane's rises to 1 as the old one's falls to 0. A change made halfway carries on from what is on
 * screen, so touching the panes in quick succession never makes the mark blink.
 */
internal class FocusFade(private val durationMs: Long = DURATION_MS) {
    private var from: Map<Int, Float> = emptyMap()
    private var startMs = 0L

    var target: Int? = null
        private set

    /** Points the mark at [paneId]. False when it is there, or on its way there, already. */
    fun moveTo(paneId: Int?, nowMs: Long, animate: Boolean = true): Boolean {
        if (paneId == target) return false
        from = levels(nowMs)
        target = paneId
        startMs = if (animate) nowMs else nowMs - durationMs
        return true
    }

    fun running(nowMs: Long): Boolean = nowMs - startMs < durationMs && (target != null || from.isNotEmpty())

    /** Pane id to 0..1; panes not marked at all are left out. */
    fun levels(nowMs: Long): Map<Int, Float> {
        val t = ((nowMs - startMs).toFloat() / durationMs).coerceIn(0f, 1f)
        // Fast at first: the pane under the finger answers at once and the end is what is soft.
        val eased = 1f - (1f - t) * (1f - t) * (1f - t)
        return (from.keys + listOfNotNull(target)).associateWith { id ->
            val start = from[id] ?: 0f
            start + ((if (id == target) 1f else 0f) - start) * eased
        }.filterValues { it > 0f }
    }

    companion object {
        const val DURATION_MS = 200L
    }
}
