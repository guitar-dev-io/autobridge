package dev.autobridge.car

import dev.autobridge.obd.Heading
import kotlin.math.ceil
import kotlin.math.floor

/**
 * The marks of the home's compass tape: a line every [STEP] degrees across [SPAN] degrees centred on
 * the heading, with the eight points named. Free of Android, so the arithmetic is tested directly.
 */
internal object CompassTape {
    const val SPAN = 120f
    const val STEP = 15

    /** [position] runs from 0 (left edge) to 1 (right edge); [label] is set on the eight points. */
    data class Tick(val position: Float, val label: String?)

    fun ticks(heading: Float): List<Tick> {
        val start = Heading.wrap(heading) - SPAN / 2f
        val first = ceil(start / STEP).toInt()
        val last = floor((start + SPAN) / STEP).toInt()
        return (first..last).map { index ->
            val degrees = index * STEP
            Tick(
                (degrees - start) / SPAN,
                if (degrees.mod(45) == 0) Heading.point(degrees.toFloat()) else null
            )
        }
    }
}
