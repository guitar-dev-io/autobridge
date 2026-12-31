package dev.autobridge.duoscreen.input

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Where the two fingers of a replayed pinch are on a [width] x [height] display: [half] either side
 * of ([x], [y]), along the display's longer side, where there is most room to spread.
 */
internal data class PinchFingers(val x: Float, val y: Float, val half: Float, val width: Int, val height: Int) {
    private val upright get() = height >= width
    private val length get() = if (upright) height else width

    fun points(): Pair<Pair<Int, Int>, Pair<Int, Int>> {
        val cx = x.roundToInt()
        val cy = y.roundToInt()
        val h = half.roundToInt()
        return if (upright) (cx to cy - h) to (cx to cy + h) else (cx - h to cy) to (cx + h to cy)
    }

    /** One step of the pinch, or null when the fingers would leave the display or meet. */
    fun step(toX: Int, toY: Int, factor: Float): PinchFingers? {
        val at = centred(toX, toY, width, height)
        val moved = copy(x = at.first, y = at.second, half = half * factor)
        return moved.takeIf { it.half in least()..it.most() }
    }

    /** As far as [factor]'s direction allows, for a step too large to replay whole. */
    fun furthest(factor: Float): PinchFingers = copy(half = if (factor > 1f) most() else least())

    fun towards(other: PinchFingers, part: Float) = copy(
        x = x + (other.x - x) * part, y = y + (other.y - y) * part, half = half + (other.half - half) * part
    )

    private fun most(): Float {
        val along = if (upright) y else x
        return length / 2f - abs(along - length / 2f) - EDGE
    }

    private fun least(): Float = length * LEAST

    companion object {
        private const val EDGE = 8

        /** Shares of the longer side. Android ignores a pinch with less than about 27 mm between the fingers. */
        private const val LEAST = 0.1f
        private const val CLOSE = 0.17f

        /** Closing starts wide apart, opening close together. */
        fun start(x: Int, y: Int, width: Int, height: Int, factor: Float): PinchFingers {
            val at = centred(x, y, width, height)
            val close = PinchFingers(at.first, at.second, maxOf(width, height) * CLOSE, width, height)
            return if (factor >= 1f) close else close.copy(half = close.most())
        }

        /** Kept in the middle half, so that both fingers have room wherever the pinch is. */
        private fun centred(x: Int, y: Int, width: Int, height: Int): Pair<Float, Float> =
            x.toFloat().coerceIn(width * 0.25f, width * 0.75f) to y.toFloat().coerceIn(height * 0.25f, height * 0.75f)
    }
}
