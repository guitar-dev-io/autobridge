package dev.autobridge.navigation.route

import dev.autobridge.logging.StructuredLog
import kotlin.math.roundToInt

/** Picks every nth refresh of the screen, and keeps count of the frames that came late. */
internal class FramePace {
    private var lastDrawn = 0L
    private var frames = 0
    private var late = 0
    private var worstMs = 0L

    /** Seconds since the frame before this one. */
    var seconds = 0.0
        private set

    /** True when the refresh at [nanos] is one to draw in, for about [fps] frames on a [refresh] Hz screen. */
    fun due(nanos: Long, refresh: Float, fps: Int): Boolean {
        val screen = refresh.takeIf { it in 20f..500f } ?: 60f
        val every = (screen / fps).roundToInt().coerceAtLeast(1)
        val period = 1_000_000_000.0 / screen
        val gone = nanos - lastDrawn
        if (lastDrawn != 0L && gone < (every - 0.5) * period) return false
        if (lastDrawn != 0L) {
            frames++
            if (gone > (every + 0.5) * period) late++
            worstMs = maxOf(worstMs, gone / 1_000_000)
        }
        seconds = if (lastDrawn == 0L) 1.0 / fps else gone / 1e9
        lastDrawn = nanos
        if (frames >= REPORT_EVERY) report()
        return true
    }

    /** Nothing moves any more: the pause that follows is not a late frame. */
    fun rest() {
        lastDrawn = 0L
    }

    /** One line in the session log, which the shared problem report carries. */
    fun report() {
        if (frames >= 30) StructuredLog.i("MapMotion", "frames=$frames late=${late * 100 / frames}% longest=${worstMs}ms")
        frames = 0
        late = 0
        worstMs = 0
    }

    private companion object {
        /** About two minutes of driving. */
        const val REPORT_EVERY = 3_600
    }
}
