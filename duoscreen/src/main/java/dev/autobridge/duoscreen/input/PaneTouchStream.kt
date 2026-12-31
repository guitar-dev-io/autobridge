package dev.autobridge.duoscreen.input

import dev.autobridge.duoscreen.layout.DuoScreenLayout.Rect
import dev.autobridge.duoscreen.layout.DuoScreenPane
import kotlin.math.abs

/**
 * The gesture lock for raw touches: every finger belongs to the pane it went down on until it is
 * lifted, wherever it travels in between. A drag that crosses the seam therefore keeps scrolling
 * the app it started in, held at that pane's edge, and never presses anything in the other one.
 * A second finger may be on the same pane (a pinch) or on the other, where it is a touch of its own.
 *
 * Points come in as layout coordinates and go out pane-local. No Android types, so it runs on the
 * JVM; [dev.autobridge.duoscreen.DuoScreenController] turns the result into injected events.
 */
internal class PaneTouchStream {
    data class Point(val paneId: Int, val pointerId: Int, val x: Int, val y: Int)

    /** A finger lifted. [last] when no finger is left on its pane; [tap] when it never went anywhere. */
    data class Lift(val at: Point, val last: Boolean, val tap: Boolean)

    private class Finger(val paneId: Int, val rect: Rect, val downX: Int, val downY: Int) {
        var moved = false
    }

    private val fingers = LinkedHashMap<Int, Finger>()

    val isEmpty: Boolean get() = fingers.isEmpty()

    fun owns(pointerId: Int): Boolean = pointerId in fingers
    fun touches(paneId: Int): Boolean = fingers.values.any { it.paneId == paneId }

    fun down(pointerId: Int, x: Int, y: Int, pane: DuoScreenPane): Point {
        // The rect is kept for the whole gesture: a pane resized under the finger must not make it jump.
        val finger = Finger(pane.id, pane.rect, x, y)
        fingers[pointerId] = finger
        return finger.local(pointerId, x, y)
    }

    /** Null for a finger that is on no pane. */
    fun move(pointerId: Int, x: Int, y: Int): Point? {
        val finger = fingers[pointerId] ?: return null
        if (abs(x - finger.downX) > TAP_SLOP_PX || abs(y - finger.downY) > TAP_SLOP_PX) finger.moved = true
        return finger.local(pointerId, x, y)
    }

    fun up(pointerId: Int, x: Int, y: Int): Lift? {
        val at = move(pointerId, x, y) ?: return null
        val finger = fingers.remove(pointerId) ?: return null
        val last = !touches(finger.paneId)
        return Lift(at, last, tap = last && !finger.moved)
    }

    fun clear() = fingers.clear()

    private fun Finger.local(pointerId: Int, x: Int, y: Int) = Point(
        paneId, pointerId,
        (x - rect.left).coerceIn(0, rect.width - 1),
        (y - rect.top).coerceIn(0, rect.height - 1)
    )

    private companion object {
        const val TAP_SLOP_PX = 24
    }
}
