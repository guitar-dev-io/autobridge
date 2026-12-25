package dev.autobridge.input

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Turns the car host's scroll distances into one finger that stays down on the phone and moves
 * with the driver's finger. The host never says where the finger is or when it lifts, so the
 * finger starts in the middle of the phone and is lifted by a fling, or by [finish] once the
 * distances stop coming.
 *
 * Pure state, not thread-safe. Only one [Segment] is out at a time: distances that arrive
 * meanwhile are added up and go out together in the next one, so a slow injector makes the steps
 * longer and never builds a queue.
 */
class LiveDrag(private val send: (Segment) -> Unit) {
    /** One piece of the finger's path. [first] puts the finger down, [last] lifts it at the end. */
    data class Segment(
        val fromX: Int, val fromY: Int, val toX: Int, val toY: Int,
        val durationMs: Long, val first: Boolean, val last: Boolean
    )

    private var width = 0
    private var height = 0
    private var x = 0
    private var y = 0
    private var pendingX = 0f
    private var pendingY = 0f
    private var directionX = 0f
    private var directionY = 0f
    private var down = false
    private var finishing = false
    private var inFlight: Segment? = null

    val isIdle: Boolean get() = !down && inFlight == null

    /** Moves the finger by a distance in phone pixels, putting it down first when needed. */
    fun moveBy(dx: Float, dy: Float, phoneWidth: Int, phoneHeight: Int) {
        if (!dx.isFinite() || !dy.isFinite() || phoneWidth <= 0 || phoneHeight <= 0) return
        if (phoneWidth != width || phoneHeight != height) {
            // The phone rotated: the finger's position means nothing on the new screen.
            if (!isIdle) {
                finish()
                return
            }
            width = phoneWidth
            height = phoneHeight
        }
        pendingX += dx
        pendingY += dy
        if (dx != 0f || dy != 0f) {
            directionX = dx
            directionY = dy
        }
        pump()
    }

    /**
     * Lifts the finger while it is still moving, so the app keeps scrolling. The velocity is in
     * phone pixels per second. Returns false when no drag is running.
     */
    fun fling(velocityX: Float, velocityY: Float): Boolean {
        if (isIdle || finishing) return !isIdle
        if (velocityX.isFinite() && velocityY.isFinite()) {
            // A fling always continues the drag, whichever sign the host gives its velocity.
            val sign = if (velocityX * directionX + velocityY * directionY < 0f) -1f else 1f
            pendingX += sign * velocityX * FLING_MS / 1000f
            pendingY += sign * velocityY * FLING_MS / 1000f
        }
        finishing = true
        pump()
        return true
    }

    /** Lifts the finger where it is. */
    fun finish() {
        pendingX = 0f
        pendingY = 0f
        if (isIdle) return
        finishing = true
        pump()
    }

    /** The injector's answer for the last segment; a failure means the finger is no longer down. */
    fun onSegmentDone(success: Boolean) {
        val done = inFlight ?: return
        inFlight = null
        if (!success) {
            down = false
            finishing = false
            pendingX = 0f
            pendingY = 0f
            return
        }
        x = done.toX
        y = done.toY
        down = !done.last
        if (!down && finishing) {
            finishing = false
            pendingX = 0f
            pendingY = 0f
        }
        pump()
    }

    private fun pump() {
        if (inFlight != null) return
        val first = !down
        if (first) {
            if (abs(pendingX) < 1f && abs(pendingY) < 1f) return
            x = width / 2
            y = height / 2
        }
        val marginX = (width * EDGE_MARGIN).roundToInt()
        val marginY = (height * EDGE_MARGIN).roundToInt()
        val toX = (x + pendingX).roundToInt().coerceIn(marginX, width - 1 - marginX)
        val toY = (y + pendingY).roundToInt().coerceIn(marginY, height - 1 - marginY)
        val blocked = (toX == x && abs(pendingX) >= 1f) || (toY == y && abs(pendingY) >= 1f)
        when {
            finishing -> emit(toX, toY, if (toX == x && toY == y) LIFT_MS else FLING_MS, first, last = true)
            // Out of room: lift without a throw and take hold again in the middle.
            blocked && !first -> emit(x, y, EDGE_HOLD_MS, first = false, last = true)
            toX != x || toY != y -> emit(toX, toY, MOVE_MS, first, last = false)
        }
    }

    private fun emit(toX: Int, toY: Int, durationMs: Long, first: Boolean, last: Boolean) {
        pendingX -= toX - x
        pendingY -= toY - y
        val segment = Segment(x, y, toX, toY, durationMs, first, last)
        inFlight = segment
        send(segment)
    }

    companion object {
        const val MOVE_MS = 16L
        const val FLING_MS = 32L
        const val LIFT_MS = 1L
        /** Longer than the 40 ms after which Android calls a finger stopped, so nothing is thrown. */
        const val EDGE_HOLD_MS = 60L
        /** Keeps the finger out of the phone's own edge gestures (Back, Home, notifications). */
        const val EDGE_MARGIN = 0.08f
    }
}
