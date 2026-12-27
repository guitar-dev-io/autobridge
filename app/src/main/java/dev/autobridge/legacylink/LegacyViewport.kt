package dev.autobridge.legacylink

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** How a picture of one size is put on a display of another. */
enum class LegacyScaling { FIT, FILL, STRETCH }

/**
 * Where the logical picture sits on the physical display. The picture is laid out at [logical]
 * size, scaled by [scaleX]/[scaleY] and moved to [left]/[top]; with [LegacyScaling.FIT] the rest of
 * the display is letterbox, with [LegacyScaling.FILL] the picture is cropped instead.
 */
data class LegacyViewport(
    val logical: LegacySize,
    val output: LegacySize,
    val left: Float,
    val top: Float,
    val scaleX: Float,
    val scaleY: Float,
) {
    fun toOutput(x: Float, y: Float): Pair<Float, Float> = (left + x * scaleX) to (top + y * scaleY)
    fun toLogical(x: Float, y: Float): Pair<Float, Float> = ((x - left) / scaleX) to ((y - top) / scaleY)

    companion object {
        const val MAX_OVERSCAN_PERCENT = 10

        /** [requested] null keeps the display's own size. */
        fun of(output: LegacySize, requested: LegacySize?, scaling: LegacyScaling): LegacyViewport {
            val logical = requested ?: output
            var sx = output.width.toFloat() / logical.width
            var sy = output.height.toFloat() / logical.height
            when (scaling) {
                LegacyScaling.FIT -> min(sx, sy).let { sx = it; sy = it }
                LegacyScaling.FILL -> max(sx, sy).let { sx = it; sy = it }
                LegacyScaling.STRETCH -> Unit
            }
            return LegacyViewport(
                logical, output,
                (output.width - logical.width * sx) / 2f,
                (output.height - logical.height * sy) / 2f,
                sx, sy,
            )
        }

        /**
         * The margin, in logical pixels, to keep clear on each side of a screen that crops its
         * edges. Returned as (horizontal, vertical).
         */
        fun overscanInsets(logical: LegacySize, percent: Int): Pair<Int, Int> {
            val p = percent.coerceIn(0, MAX_OVERSCAN_PERCENT) / 100f
            return (logical.width * p).roundToInt() to (logical.height * p).roundToInt()
        }

        /**
         * The density to draw at. HDMI receivers report all sorts of values, so it follows the
         * picture's height: 600 px reads as 160 dpi, and small screens never go under 140 so that
         * touch targets stay large.
         */
        fun autoDensityDpi(logical: LegacySize): Int =
            (min(logical.width, logical.height) * 160 / 600).coerceIn(140, 320)
    }
}
