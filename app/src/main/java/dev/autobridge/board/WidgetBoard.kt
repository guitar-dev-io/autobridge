package dev.autobridge.board

/**
 * The widget board: which widgets the user put on it, and where. Pure Kotlin, so the placement
 * rules and the saved form are tested on the JVM.
 *
 * Places are cells of a fixed [COLUMNS] x [ROWS] grid rather than pixels, so one arrangement fits
 * an 800x480 and a 1280x720 head unit alike.
 */
enum class WidgetType(
    val minW: Int,
    val minH: Int,
    val defaultW: Int,
    val defaultH: Int,
    /** Whether the widget needs a [BoardWidget.param]: which gauge, or which place a shortcut opens. */
    val needsParam: Boolean = false
) {
    CLOCK(2, 1, 2, 2),
    NOW_PLAYING(3, 2, 4, 3),
    NAVIGATION(3, 2, 4, 3),
    SPEED(2, 2, 2, 2),
    GAUGE(2, 2, 2, 2, needsParam = true),
    WEATHER(2, 1, 2, 2),
    TRIP(2, 1, 2, 2),
    PARKING(2, 1, 2, 1),
    FUEL(2, 1, 2, 1),
    MAINTENANCE(2, 1, 2, 1),
    SYSTEM(2, 1, 2, 1),
    SHORTCUT(1, 1, 2, 1, needsParam = true)
}

data class BoardWidget(
    val type: WidgetType,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
    val param: String = ""
) {
    fun overlaps(o: BoardWidget): Boolean = x < o.x + o.w && o.x < x + w && y < o.y + o.h && o.y < y + h

    fun covers(cellX: Int, cellY: Int): Boolean = cellX in x until x + w && cellY in y until y + h
}

/** A widget's place in pixels. */
data class BoardRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    fun contains(px: Float, py: Float): Boolean = px >= left && px < right && py >= top && py < bottom
}

/** The widgets on the board. Every operation returns a board on which nothing overlaps. */
data class WidgetBoard(val widgets: List<BoardWidget> = emptyList()) {

    private fun free(candidate: BoardWidget, ignore: Int = -1): Boolean =
        inside(candidate) && widgets.indices.none { it != ignore && widgets[it].overlaps(candidate) }

    /**
     * Widget [index] with its corner at [x], [y], kept on the board. Dropped on exactly one widget
     * of the same size, the two swap places; dropped on anything else in the way, null.
     */
    fun move(index: Int, x: Int, y: Int): WidgetBoard? {
        val widget = widgets.getOrNull(index) ?: return null
        val moved = widget.copy(x = x.coerceIn(0, COLUMNS - widget.w), y = y.coerceIn(0, ROWS - widget.h))
        if (free(moved, index)) return replace(index, moved)
        val inWay = widgets.indices.filter { it != index && widgets[it].overlaps(moved) }
        val other = inWay.singleOrNull()?.let { widgets[it] } ?: return null
        if (other.w != widget.w || other.h != widget.h) return null
        // Swap: each takes the other's corner, which is free by construction.
        val next = widgets.toMutableList()
        next[index] = widget.copy(x = other.x, y = other.y)
        next[inWay.single()] = other.copy(x = widget.x, y = widget.y)
        return WidgetBoard(next)
    }

    /** Widget [index] at [w] x [h] cells, within its minimum and the board; null when in the way. */
    fun resize(index: Int, w: Int, h: Int): WidgetBoard? {
        val widget = widgets.getOrNull(index) ?: return null
        val sized = widget.copy(
            w = w.coerceIn(widget.type.minW, maxOf(widget.type.minW, COLUMNS - widget.x)),
            h = h.coerceIn(widget.type.minH, maxOf(widget.type.minH, ROWS - widget.y))
        )
        return if (free(sized, index)) replace(index, sized) else null
    }

    /** A new widget in the first free place, at its usual size or else its smallest; null when full. */
    fun add(type: WidgetType, param: String = ""): WidgetBoard? {
        if (type.needsParam && !validParam(param)) return null
        val sizes = listOf(type.defaultW to type.defaultH, type.minW to type.minH)
        for ((w, h) in sizes) {
            for (y in 0..ROWS - h) for (x in 0..COLUMNS - w) {
                val candidate = BoardWidget(type, x, y, w, h, param)
                if (free(candidate)) return WidgetBoard(widgets + candidate)
            }
        }
        return null
    }

    fun remove(index: Int): WidgetBoard =
        if (index in widgets.indices) WidgetBoard(widgets.filterIndexed { i, _ -> i != index }) else this

    /** The widget covering a cell, or -1. */
    fun at(cellX: Int, cellY: Int): Int = widgets.indexOfFirst { it.covers(cellX, cellY) }

    private fun replace(index: Int, widget: BoardWidget) =
        WidgetBoard(widgets.toMutableList().also { it[index] = widget })

    fun encode(): String = VERSION + widgets.joinToString("") {
        ";${it.type.name}@${it.x},${it.y},${it.w},${it.h}" + if (it.param.isEmpty()) "" else "=${it.param}"
    }

    companion object {
        const val COLUMNS = 8
        const val ROWS = 6
        private const val VERSION = "v1"
        private val PARAM = Regex("[A-Za-z0-9_]{1,32}")

        fun validParam(param: String) = PARAM.matches(param)

        private fun inside(w: BoardWidget) =
            w.x >= 0 && w.y >= 0 && w.w >= w.type.minW && w.h >= w.type.minH &&
                w.x + w.w <= COLUMNS && w.y + w.h <= ROWS

        /** What a board starts as. It covers the whole grid, so every part of it shows something. */
        val DEFAULT = WidgetBoard(
            listOf(
                BoardWidget(WidgetType.NOW_PLAYING, 0, 0, 4, 3),
                BoardWidget(WidgetType.NAVIGATION, 0, 3, 4, 3),
                BoardWidget(WidgetType.CLOCK, 4, 0, 4, 2),
                BoardWidget(WidgetType.SPEED, 4, 2, 2, 2),
                BoardWidget(WidgetType.GAUGE, 6, 2, 2, 2, "rpm"),
                BoardWidget(WidgetType.WEATHER, 4, 4, 2, 2),
                BoardWidget(WidgetType.TRIP, 6, 4, 2, 2)
            )
        )

        /**
         * The saved board. Nothing saved, or text this version cannot read at all, is [DEFAULT];
         * a single bad or overlapping widget is left out and the rest kept.
         */
        fun decode(text: String?): WidgetBoard {
            val parts = text?.split(';') ?: return DEFAULT
            if (parts.first() != VERSION) return DEFAULT
            var board = WidgetBoard()
            for (part in parts.drop(1)) {
                val type = WidgetType.entries.firstOrNull { it.name == part.substringBefore('@') } ?: continue
                val numbers = part.substringAfter('@', "").substringBefore('=').split(',').mapNotNull { it.toIntOrNull() }
                if (numbers.size != 4) continue
                val param = part.substringAfter('=', "")
                if (type.needsParam && !validParam(param)) continue
                val widget = BoardWidget(type, numbers[0], numbers[1], numbers[2], numbers[3], if (type.needsParam) param else "")
                if (board.free(widget)) board = WidgetBoard(board.widgets + widget)
            }
            return board
        }

        /** Where [widget] is drawn on a surface area [area]. */
        fun rect(area: BoardRect, widget: BoardWidget): BoardRect {
            val cw = area.width / COLUMNS
            val ch = area.height / ROWS
            return BoardRect(
                area.left + widget.x * cw, area.top + widget.y * ch,
                area.left + (widget.x + widget.w) * cw, area.top + (widget.y + widget.h) * ch
            )
        }
    }
}

/** The Now Playing widget's previous, play and next buttons: one place for drawing and tapping. */
object NowPlayingButtons {
    enum class Button { PREVIOUS, PLAY, NEXT }

    fun rects(card: BoardRect, density: Float): Map<Button, BoardRect> {
        val pad = 10f * density
        val size = minOf(card.height * 0.34f, (card.width - pad * 4f) / 3f, 72f * density)
        val top = card.bottom - pad - size
        val cx = (card.left + card.right) / 2f
        val step = size + pad
        return Button.entries.associateWith {
            val left = cx - size / 2f + (it.ordinal - 1) * step
            BoardRect(left, top, left + size, top + size)
        }
    }
}
