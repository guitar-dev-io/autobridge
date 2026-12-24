package dev.autobridge.boxmode.layout

import dev.autobridge.duoscreen.layout.DuoScreenLayout.Rect
import dev.autobridge.duoscreen.layout.DuoScreenPane
import dev.autobridge.duoscreen.layout.DuoScreenPaneSet

/** Box Mode's arrangements. [panes] is how many are visible, [mainShare] the first pane's share. */
enum class BoxPreset(val panes: Int, val mainShare: Float) {
    SINGLE(1, 1f),
    DUO_50_50(2, 0.5f),
    DUO_70_30(2, 0.7f),
    DUO_30_70(2, 0.3f),

    /** One main pane, and two sharing the rest one above the other. */
    TRIPLE(3, 0.6f)
}

/** The car screen to lay out: pixels, and the density that says how big they are. */
data class BoxScreen(val width: Int, val height: Int, val densityDpi: Int) {
    init {
        require(width > 0 && height > 0 && densityDpi > 0) { "bad screen $width x $height @ $densityDpi" }
    }

    /** Same threshold as Duo Screen's own presets: nearly square is already too narrow to split sideways. */
    val stacks: Boolean get() = height >= width * 0.9f
    fun dp(px: Int): Float = px * 160f / densityDpi
}

/**
 * Which pane sits where. Immutable; every change returns a new layout.
 *
 * [order] lists every pane the user has, most prominent first; the preset shows the first few.
 * Rects, hit testing and z-order are Duo Screen's own [DuoScreenPaneSet].
 */
data class BoxLayout(
    val screen: BoxScreen,
    val order: List<Int>,
    val preset: BoxPreset,
    val fullscreen: Int? = null
) {
    init {
        require(order.isNotEmpty() && order.distinct().size == order.size) { "bad pane order $order" }
    }

    /** What is really shown: the chosen preset, or a simpler one when a pane would be too small. */
    val effectivePreset: BoxPreset = simpler(preset).first { it == BoxPreset.SINGLE || (it.panes <= order.size && fits(it)) }

    val panes: DuoScreenPaneSet = DuoScreenPaneSet.of(
        fullscreen?.takeIf { it in order }?.let { listOf(DuoScreenPane(it, null, Rect(0, 0, screen.width, screen.height))) }
            ?: rects(effectivePreset).mapIndexed { index, rect -> DuoScreenPane(order[index], null, rect) }
    )

    fun withPreset(next: BoxPreset) = copy(preset = next, fullscreen = null)

    fun toggleFullscreen(pane: Int) = copy(fullscreen = if (fullscreen == pane) null else pane)

    /** The two most prominent panes trade places. */
    fun swapped(): BoxLayout =
        if (order.size < 2) this else copy(order = listOf(order[1], order[0]) + order.drop(2), fullscreen = null)

    /** The same arrangement on another screen, e.g. after connecting to a different car. */
    fun on(next: BoxScreen) = copy(screen = next)

    private fun fits(candidate: BoxPreset) =
        rects(candidate).all { screen.dp(it.width) >= MIN_WIDTH_DP && screen.dp(it.height) >= MIN_HEIGHT_DP }

    private fun rects(preset: BoxPreset): List<Rect> {
        val whole = Rect(0, 0, screen.width, screen.height)
        if (preset == BoxPreset.SINGLE) return listOf(whole)
        val (main, rest) = split(whole, preset.mainShare, sideways = !screen.stacks)
        if (preset.panes == 2) return listOf(main, rest)
        val (second, third) = split(rest, 0.5f, sideways = screen.stacks)
        return listOf(main, second, third)
    }

    private companion object {
        /** Narrower than this a pane cannot hold a readable title and a car-sized button. */
        const val MIN_WIDTH_DP = 200f
        const val MIN_HEIGHT_DP = 140f

        fun simpler(preset: BoxPreset) = when (preset) {
            BoxPreset.TRIPLE -> listOf(BoxPreset.TRIPLE, BoxPreset.DUO_50_50, BoxPreset.SINGLE)
            BoxPreset.DUO_70_30, BoxPreset.DUO_30_70 -> listOf(preset, BoxPreset.DUO_50_50, BoxPreset.SINGLE)
            else -> listOf(preset, BoxPreset.SINGLE)
        }

        /** Two rects that tile [area] exactly; the second takes the rounding. */
        fun split(area: Rect, share: Float, sideways: Boolean): Pair<Rect, Rect> =
            if (sideways) {
                val width = Math.round(area.width * share)
                area.copy(width = width) to area.copy(left = area.left + width, width = area.width - width)
            } else {
                val height = Math.round(area.height * share)
                area.copy(height = height) to area.copy(top = area.top + height, height = area.height - height)
            }
    }
}
