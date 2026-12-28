package dev.autobridge.legacylink

/** A box in logical pixels. */
data class PaneRect(val left: Int, val top: Int, val width: Int, val height: Int) {
    val right: Int get() = left + width
    val bottom: Int get() = top + height
}

/**
 * LegacyLink's own split of its own screen: the home beside (or above) a second panel. Both panes
 * are AutoBridge views, so no privilege is needed; running other apps side by side is Duo Screen's
 * job and needs Shizuku, root or ADB as before.
 *
 * [mainPercent] is the home's share; [stacked] puts the panel under it instead of beside it.
 */
enum class LegacyPaneLayout(val mainPercent: Int, val stacked: Boolean) {
    FULL(100, false),
    SIDE_50(50, false), SIDE_70(70, false), SIDE_30(30, false),
    STACK_50(50, true), STACK_70(70, true), STACK_30(30, true);

    companion object {
        /** The shares offered for the home, in percent. */
        val SHARES = listOf(30, 50, 70)

        fun of(stacked: Boolean, mainPercent: Int): LegacyPaneLayout =
            entries.first { it != FULL && it.stacked == stacked && it.mainPercent == mainPercent }
    }

    /** The home's box and the panel's, the panel null when the home has the whole screen. */
    fun split(area: PaneRect, gap: Int): Pair<PaneRect, PaneRect?> {
        if (this == FULL) return area to null
        return if (stacked) {
            val main = (area.height - gap) * mainPercent / 100
            area.copy(height = main) to
                area.copy(top = area.top + main + gap, height = area.height - gap - main)
        } else {
            val main = (area.width - gap) * mainPercent / 100
            area.copy(width = main) to
                area.copy(left = area.left + main + gap, width = area.width - gap - main)
        }
    }
}
