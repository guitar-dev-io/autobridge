package dev.autobridge.browser

/**
 * Decides whether a page whose render process died may be loaded again by itself.
 *
 * One crash is usually the system reclaiming memory, and reloading is what the user wants. A page
 * that brings the renderer down every time would reload for ever, so after [maxReloads] automatic
 * reloads within [windowMs] the answer is no, and the caller shows its "did not load, tap to
 * retry" state instead. Refused crashes count too: a manual retry that crashes again goes straight
 * back to that state.
 *
 * One guard per page slot, not per URL — a crashing page can redirect or rewrite its address.
 */
class RenderCrashGuard(
    private val maxReloads: Int = MAX_RELOADS,
    private val windowMs: Long = WINDOW_MS,
    private val now: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    private val crashes = ArrayDeque<Long>()

    /** Records a crash; true when the page may be reloaded without asking. */
    fun allowReload(): Boolean {
        val time = now()
        while (crashes.isNotEmpty() && time - crashes.first() >= windowMs) crashes.removeFirst()
        crashes.addLast(time)
        // Only the newest ones can still decide anything.
        while (crashes.size > maxReloads + 1) crashes.removeFirst()
        return crashes.size <= maxReloads
    }

    companion object {
        const val MAX_RELOADS = 2
        const val WINDOW_MS = 5 * 60_000L
    }
}
