package dev.autobridge.livemap

import dev.autobridge.car.MenuBox
import dev.autobridge.livemap.LiveMapFeature.Size

/** What a control on the map does. */
internal enum class LiveMapAction { START, STOP, OPEN_MAPS, EXPAND, COMPACT, FULLSCREEN, EXIT_FULLSCREEN }

internal data class LiveMapButton(val action: LiveMapAction, val box: MenuBox)

/** Where the map and its controls go. Pure geometry in surface pixels, tested on the JVM. */
internal object LiveMapWidgetLayout {
    /** A control is at least this big, the size the car home's own round controls have. */
    const val BUTTON_DP = 52f
    private const val GAP_DP = 8f
    private const val COMPACT_SHARE = 0.38f
    private const val EXPANDED_SHARE = 0.62f

    /** What the home needs across, or down, to stay a home. */
    private const val MIN_HOME_WIDTH_DP = 300f
    private const val MIN_HOME_HEIGHT_DP = 200f

    /** [home] is null when the map covers everything. */
    data class Split(val map: MenuBox, val home: MenuBox?)

    /** The map takes the left of a wide surface and the top of a tall one; the home gets the rest. */
    fun split(safe: MenuBox, size: Size, density: Float): Split {
        if (size == Size.FULLSCREEN) return Split(safe, null)
        val share = if (size == Size.EXPANDED) EXPANDED_SHARE else COMPACT_SHARE
        val gap = GAP_DP * density
        return if (safe.width >= safe.height) {
            val width = capped(safe.width, share, MIN_HOME_WIDTH_DP * density + gap)
            Split(safe.copy(right = safe.left + width), safe.copy(left = safe.left + width + gap))
        } else {
            val height = capped(safe.height, share, MIN_HOME_HEIGHT_DP * density + gap)
            Split(safe.copy(bottom = safe.top + height), safe.copy(top = safe.top + height + gap))
        }
    }

    /** [share] of [length], less when the home would be squeezed under [reserve]; never under a third. */
    private fun capped(length: Float, share: Float, reserve: Float): Float =
        minOf(length * share, maxOf(length - reserve, length / 3f))

    /**
     * The controls for [state] in the bottom right corner of [map], most needed first; what does
     * not fit across is left out. [size] is null where the map cannot be resized from its own
     * controls (Multi-app has the seam for that).
     */
    fun buttons(map: MenuBox, state: LiveMapState, size: Size?, density: Float): List<LiveMapButton> {
        val live = state == LiveMapState.CONNECTING || state == LiveMapState.CAPTURING || state == LiveMapState.PAUSED
        val wanted = buildList {
            if (live) add(LiveMapAction.OPEN_MAPS)
            when (size) {
                Size.FULLSCREEN -> add(LiveMapAction.EXIT_FULLSCREEN)
                Size.COMPACT -> { add(LiveMapAction.EXPAND); add(LiveMapAction.FULLSCREEN) }
                Size.EXPANDED -> { add(LiveMapAction.COMPACT); add(LiveMapAction.FULLSCREEN) }
                null -> Unit
            }
            if (live) add(LiveMapAction.STOP)
        }
        val button = BUTTON_DP * density
        val gap = GAP_DP * density
        val fits = ((map.width - gap) / (button + gap)).toInt().coerceAtLeast(1)
        val top = map.bottom - gap - button
        return wanted.take(fits).mapIndexed { index, action ->
            val right = map.right - gap - index * (button + gap)
            LiveMapButton(action, MenuBox(right - button, top, right, top + button))
        }
    }

    /** The wide Start button, under the text of a map that is not running. */
    fun startButton(map: MenuBox, top: Float, density: Float): LiveMapButton {
        val width = minOf(map.width - 2 * GAP_DP * density, 260f * density)
        return LiveMapButton(
            LiveMapAction.START,
            MenuBox(map.centerX - width / 2, top, map.centerX + width / 2, top + BUTTON_DP * density)
        )
    }
}
