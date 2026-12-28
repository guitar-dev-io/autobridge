package dev.autobridge.navigation.route

/** Where the floating map sits: a corner, one of two sizes, and whether it is folded away. */
data class FloatingState(
    val corner: Corner = Corner.BOTTOM_END,
    val large: Boolean = false,
    val minimized: Boolean = false
) {
    enum class Corner { TOP_START, TOP_END, BOTTOM_END, BOTTOM_START }

    /** The next corner round, for surfaces that cannot report a drag. */
    fun moved() = copy(corner = Corner.entries[(corner.ordinal + 1) % Corner.entries.size])

    fun encode() = "${corner.name}:$large:$minimized"

    companion object {
        fun decode(text: String?): FloatingState {
            val parts = text?.split(':') ?: return FloatingState()
            val corner = Corner.entries.firstOrNull { it.name == parts.getOrNull(0) } ?: return FloatingState()
            return FloatingState(corner, parts.getOrNull(1) == "true", parts.getOrNull(2) == "true")
        }
    }
}

/**
 * The floating map's place inside [area], which is what the system bars and the car's own chrome
 * leave free. Snapping to corners is what keeps it off the middle of the screen and its buttons.
 */
object FloatingWindow {
    data class Box(val left: Int, val top: Int, val width: Int, val height: Int) {
        val right get() = left + width
        val bottom get() = top + height
        fun contains(x: Float, y: Float) = x >= left && x < right && y >= top && y < bottom
    }

    fun place(area: Box, state: FloatingState, margin: Int, minimizedSide: Int): Box {
        val room = minOf(area.width, area.height) - 2 * margin
        val width: Int
        val height: Int
        if (state.minimized) {
            width = minOf(minimizedSide, room)
            height = width
        } else {
            val share = if (state.large) 0.5f else 0.34f
            // Never too narrow to read: about 200 dp, whatever share of a phone that is.
            val narrowest = minimizedSide * if (state.large) 4 else 3
            width = (area.width * share).toInt().coerceIn(minOf(narrowest, area.width - 2 * margin), area.width - 2 * margin)
            height = (width * 0.72f).toInt().coerceAtMost(area.height - 2 * margin)
        }
        val start = state.corner == FloatingState.Corner.TOP_START || state.corner == FloatingState.Corner.BOTTOM_START
        val top = state.corner == FloatingState.Corner.TOP_START || state.corner == FloatingState.Corner.TOP_END
        return Box(
            if (start) area.left + margin else area.right - margin - width,
            if (top) area.top + margin else area.bottom - margin - height,
            width, height
        )
    }

    /** The corner nearest to where a drag left the window's centre. */
    fun snap(area: Box, centerX: Float, centerY: Float): FloatingState.Corner {
        val start = centerX < area.left + area.width / 2f
        val top = centerY < area.top + area.height / 2f
        return when {
            top && start -> FloatingState.Corner.TOP_START
            top -> FloatingState.Corner.TOP_END
            start -> FloatingState.Corner.BOTTOM_START
            else -> FloatingState.Corner.BOTTOM_END
        }
    }
}
