package dev.autobridge.duoscreen.render

import dev.autobridge.duoscreen.layout.DuoScreenLayout.Rect

/** Where a picture that must keep its shape goes. Pure, so it is tested on the JVM. */
object ContentFit {
    /** The largest [width] x [height]-shaped rect centred inside [box]. */
    fun inside(width: Int, height: Int, box: Rect): Rect {
        if (width <= 0 || height <= 0 || box.width <= 0 || box.height <= 0) return box
        val scale = minOf(box.width.toDouble() / width, box.height.toDouble() / height)
        val w = Math.round(width * scale).toInt().coerceIn(1, box.width)
        val h = Math.round(height * scale).toInt().coerceIn(1, box.height)
        return Rect(box.left + (box.width - w) / 2, box.top + (box.height - h) / 2, w, h)
    }

    /**
     * The buffer to capture a [width] x [height] window into when it is shown in a [boxWidth] x
     * [boxHeight] box: its own shape, as big as it is shown and never bigger than it is, so no
     * pixel is captured only to be thrown away. Even sizes, which every GPU and codec takes.
     */
    fun buffer(width: Int, height: Int, boxWidth: Int, boxHeight: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return even(boxWidth) to even(boxHeight)
        val scale = minOf(1.0, boxWidth.toDouble() / width, boxHeight.toDouble() / height)
        return even((width * scale).toInt()) to even((height * scale).toInt())
    }

    private fun even(value: Int): Int = (value and 1.inv()).coerceAtLeast(2)
}
