package dev.autobridge.navigation

/** Where the widget sits on a surface that already shows something else. */
enum class NavPosition { OFF, LEFT, RIGHT, TOP, BOTTOM }

/** How much of the surface the widget takes. FULL covers it. */
enum class NavSize(val fraction: Float) { COMPACT(0.26f), THIRD(0.36f), HALF(0.5f), FULL(1f) }

data class NavRect(val left: Int, val top: Int, val width: Int, val height: Int) {
    val right: Int get() = left + width
    val bottom: Int get() = top + height
}

/** [widget] is where to draw (null: nowhere); [rest] is what stays for the surface's own content. */
data class NavSplit(val widget: NavRect?, val rest: NavRect)

object NavSlot {
    /** A band along the top or bottom is shallower than a side column is wide. */
    private const val BAND_SCALE = 0.72f

    /** Past this many times wider than tall, a card over a map would be too shallow to read. */
    private const val BAND_SHAPE = 2f
    private const val BAND_CARD_SHARE = 0.5f

    fun split(area: NavRect, position: NavPosition, size: NavSize): NavSplit {
        if (position == NavPosition.OFF || area.width <= 0 || area.height <= 0) return NavSplit(null, area)
        if (size == NavSize.FULL) return NavSplit(area, NavRect(area.left, area.top, 0, 0))
        val side = position == NavPosition.LEFT || position == NavPosition.RIGHT
        // A tall surface has no width to spare: a side column becomes a band above.
        val where = if (side && area.height > area.width) {
            if (position == NavPosition.LEFT) NavPosition.TOP else NavPosition.BOTTOM
        } else position
        return when (where) {
            NavPosition.LEFT, NavPosition.RIGHT -> {
                val w = (area.width * size.fraction).toInt()
                val left = where == NavPosition.LEFT
                NavSplit(
                    NavRect(if (left) area.left else area.right - w, area.top, w, area.height),
                    NavRect(if (left) area.left + w else area.left, area.top, area.width - w, area.height)
                )
            }
            else -> {
                val h = (area.height * size.fraction * BAND_SCALE).toInt()
                val top = where == NavPosition.TOP
                NavSplit(
                    NavRect(area.left, if (top) area.top else area.bottom - h, area.width, h),
                    NavRect(area.left, if (top) area.top + h else area.top, area.width, area.height - h)
                )
            }
        }
    }

    /**
     * The card and the map that share [panel]: the card over the top [share] of a column with the
     * map under it, or the two side by side in a band.
     */
    fun withMap(panel: NavRect, share: Float): Pair<NavRect, NavRect> {
        if (panel.width > panel.height * BAND_SHAPE) {
            val width = (panel.width * BAND_CARD_SHARE).toInt()
            return NavRect(panel.left, panel.top, width, panel.height) to
                NavRect(panel.left + width, panel.top, panel.width - width, panel.height)
        }
        val height = (panel.height * share).toInt()
        return NavRect(panel.left, panel.top, panel.width, height) to
            NavRect(panel.left, panel.top + height, panel.width, panel.height - height)
    }
}
