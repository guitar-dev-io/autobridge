package dev.autobridge.obd

import kotlin.math.ceil
import kotlin.math.min

/** One gauge's place on the car surface, in pixels. */
data class GaugeCell(
    val gauge: Gauge,
    val kind: CellKind,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

data class GaugeCarPage(val headerHeight: Float, val cells: List<GaugeCell>)

/**
 * Where a [GaugePage]'s gauges go on the car's drawing surface.
 *
 * Pure geometry, so the rules can be tested without a head unit: every cell stays inside the safe
 * area, no two overlap, and the split depends on the shape of the screen, because a tall tile has
 * no room for a name and a number side by side. On a tall screen the tiles go in as many columns as
 * make their text largest, usually one: three narrow columns would each be mostly empty. [compute] takes the layout from the page, so any
 * page the user arranges on the phone gets the same guarantees.
 */
object GaugeCarLayout {

    fun compute(left: Float, top: Float, right: Float, bottom: Float, density: Float, page: GaugePage, straightScale: Boolean = false): GaugeCarPage {
        val gap = 10f * density
        val headerHeight = 38f * density
        val width = right - left
        val bodyTop = top + headerHeight + gap
        val bodyHeight = bottom - bodyTop
        val aspect = if (bodyHeight > 0f) width / bodyHeight else 1f
        val cells = ArrayList<GaugeCell>()
        val gauges = page.gauges
        fun take(from: Int, count: Int) = gauges.subList(from, from + count)
        fun grid(list: List<Gauge>, kind: CellKind, l: Float, t: Float, r: Float, b: Float, columns: Int) =
            place(cells, list, kind, l, t, r, b, columns, gap)

        val tall = aspect < TALL
        /** The usual number of [columns], or on a tall screen the one that draws the tiles largest. */
        fun tiles(from: Int, count: Int, l: Float, t: Float, r: Float, b: Float, columns: Int) {
            val best = if (!tall) columns else (1..columns).maxBy { textRoom(count, it, r - l, b - t, gap) }
            grid(take(from, count), CellKind.TILE, l, t, r, b, best)
        }

        when (page.layout) {
            PageLayout.DASH -> {
                // One card around everything, so the cells keep a gap from its edge.
                val l = left + gap
                val r = right - gap
                val t = bodyTop + gap
                val b = bottom - gap
                val beside = aspect >= DASH_BESIDE
                val faceHeight = if (beside) b - t else min((b - t) * 0.58f, (r - l) * 1.1f)
                val faceWidth = if (beside) min(faceHeight, (r - l) * 0.5f) else r - l
                val faceLeft = (l + r - faceWidth) / 2f
                val split = t + faceHeight * DASH_SCALE
                if (straightScale) grid(take(0, 1), CellKind.DIAL, l, t, r, split, 1)
                else grid(take(0, 1), CellKind.DIAL, faceLeft, t, faceLeft + faceWidth, split, 1)
                grid(take(1, 1), CellKind.DIAL, faceLeft, split, faceLeft + faceWidth, t + faceHeight, 1)
                if (beside) {
                    val top = if (straightScale) split + gap else t
                    // Without a card of its own, a tall value would have its name far above its number.
                    val side = faceLeft - gap - l
                    val spare = ((b - top - gap) / 2f - side * 0.7f).coerceAtLeast(0f)
                    for ((from, x) in listOf(2 to l, 4 to faceLeft + faceWidth + gap)) for (row in 0..1) {
                        val rowTop = top + row * ((b - top + gap) / 2f) + spare / 2f
                        val rowBottom = rowTop + (b - top - gap) / 2f - spare
                        grid(take(from + row, 1), CellKind.TILE, x, rowTop, x + side, rowBottom, 1)
                    }
                } else {
                    val top = t + faceHeight + gap
                    grid(take(2, 4), CellKind.TILE, l, top, r, min(b, top + (r - l) * 0.7f), 2)
                }
            }
            PageLayout.DIAL1 -> {
                // A dial is round: a card much taller than wide would leave its name far below it.
                val spare = (bodyHeight - width * 1.1f).coerceAtLeast(0f) / 2f
                grid(take(0, 1), CellKind.DIAL, left, bodyTop + spare, right, bottom - spare, 1)
            }
            PageLayout.DIALS2 -> grid(take(0, 2), CellKind.DIAL, left, bodyTop, right, bottom, if (aspect >= 1.2f) 2 else 1)
            PageLayout.DIALS3 -> grid(take(0, 3), CellKind.DIAL, left, bodyTop, right, bottom, if (aspect >= 1.6f) 3 else 1)
            PageLayout.DIALS2_TILES3 -> {
                val dialHeight = if (tall) min(bodyHeight * 0.5f, width / 2f * 1.05f) else bodyHeight * 0.64f
                grid(take(0, 2), CellKind.DIAL, left, bodyTop, right, bodyTop + dialHeight, 2)
                tiles(2, 3, left, bodyTop + dialHeight + gap, right, bottom, 3)
            }
            PageLayout.DIAL1_TILES4 -> if (aspect >= 1.4f) {
                val split = left + (right - left) * 0.4f
                grid(take(0, 1), CellKind.DIAL, left, bodyTop, split - gap / 2f, bottom, 1)
                grid(take(1, 4), CellKind.TILE, split + gap / 2f, bodyTop, right, bottom, 2)
            } else {
                val dialHeight = min(bodyHeight * 0.45f, width)
                grid(take(0, 1), CellKind.DIAL, left, bodyTop, right, bodyTop + dialHeight, 1)
                tiles(1, 4, left, bodyTop + dialHeight + gap, right, bottom, 2)
            }
            PageLayout.TILES4 -> tiles(0, 4, left, bodyTop, right, bottom, 2)
            PageLayout.TILES6 -> tiles(0, 6, left, bodyTop, right, bottom, if (aspect >= 1.8f) 3 else 2)
            // Four columns only on a screen wide enough that the tiles stay wider than tall; a
            // squarer one gets two columns of four rows.
            PageLayout.TILES8 -> tiles(0, 8, left, bodyTop, right, bottom, if (aspect >= 2f) 4 else 2)
        }
        return GaugeCarPage(headerHeight, cells)
    }

    /** What a tile's text is sized from: its height, or its width when it is the tighter of the two. */
    fun textBase(width: Float, height: Float): Float = min(height, width * 0.6f)

    private fun textRoom(count: Int, columns: Int, width: Float, height: Float, gap: Float): Float {
        val rows = ceil(count / columns.toFloat()).toInt()
        return textBase((width - gap * (columns - 1)) / columns, (height - gap * (rows - 1)) / rows)
    }

    /** Width over height from which a dash has its small values beside the face, not under it. */
    private const val DASH_BESIDE = 1.15f

    /** The share of a dash's face its first gauge gets; the second has the rest. */
    private const val DASH_SCALE = 0.32f

    /** Width over height below which a screen counts as tall. */
    private const val TALL = 0.9f

    private fun place(
        out: MutableList<GaugeCell>,
        gauges: List<Gauge>,
        kind: CellKind,
        left: Float, top: Float, right: Float, bottom: Float,
        columns: Int,
        gap: Float,
    ) {
        val rows = ceil(gauges.size / columns.toFloat()).toInt()
        val cellWidth = (right - left - gap * (columns - 1)) / columns
        val cellHeight = (bottom - top - gap * (rows - 1)) / rows
        gauges.forEachIndexed { index, gauge ->
            val column = index % columns
            val row = index / columns
            val x = left + column * (cellWidth + gap)
            val y = top + row * (cellHeight + gap)
            out += GaugeCell(gauge, kind, x, y, x + cellWidth, y + cellHeight)
        }
    }
}
