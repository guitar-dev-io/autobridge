package dev.autobridge.boxmode.input

import dev.autobridge.boxmode.layout.BoxLayout

enum class TouchAction { DOWN, MOVE, UP, CANCEL }

data class TouchPoint(val id: Int, val x: Int, val y: Int)

/** One report from the car's touch panel: every finger down, and the one that changed. */
data class CarTouch(val action: TouchAction, val points: List<TouchPoint>, val actionIndex: Int = 0)

/** One finger in one pane, in that pane's own pixels. */
data class PaneTouch(val pane: Int, val pointer: Int, val action: TouchAction, val x: Int, val y: Int)

/**
 * Sends each finger to the pane it went down in, until it lifts.
 *
 * Duo Screen's `DuoScreenInputRouter` cannot do this job: it works from the car app library's
 * gestures, whose scrolls carry no position, while a projecting phone gets the raw panel reports.
 *
 * A finger keeps its pane when it slides over a neighbour, so two panes can be dragged at once and
 * a swipe never presses something in the pane next door. Output only ever reaches panes Box Mode
 * draws itself; nothing here can touch another app.
 */
class BoxTouchRouter(private val deliver: (PaneTouch) -> Unit) {
    private class Grab(val pane: Int, var x: Int, var y: Int)

    private val grabs = LinkedHashMap<Int, Grab>()

    /** [mayTouch] is asked on every report, so a pane that becomes parked-only mid-drag lets go. */
    fun onTouch(touch: CarTouch, layout: BoxLayout, mayTouch: (Int) -> Boolean) {
        if (touch.action == TouchAction.CANCEL) return cancelAll()
        val changed = touch.points.getOrNull(touch.actionIndex)
        if (touch.action == TouchAction.DOWN && changed != null) {
            // A panel that lost the UP: end the old gesture before the same id starts another.
            cancel(changed.id)
            val pane = layout.panes.paneAt(changed.x, changed.y)
            if (pane != null && mayTouch(pane.id)) {
                val grab = Grab(pane.id, changed.x - pane.rect.left, changed.y - pane.rect.top)
                grabs[changed.id] = grab
                deliver(PaneTouch(grab.pane, changed.id, TouchAction.DOWN, grab.x, grab.y))
            }
            return
        }
        for (point in touch.points) {
            val grab = grabs[point.id] ?: continue
            val pane = layout.panes.pane(grab.pane)
            if (pane == null || !mayTouch(grab.pane)) {
                cancel(point.id)
                continue
            }
            val x = point.x - pane.rect.left
            val y = point.y - pane.rect.top
            val lifted = touch.action == TouchAction.UP && point.id == changed?.id
            if (!lifted && x == grab.x && y == grab.y) continue
            grab.x = x
            grab.y = y
            if (lifted) grabs.remove(point.id)
            deliver(PaneTouch(grab.pane, point.id, if (lifted) TouchAction.UP else TouchAction.MOVE, x, y))
        }
    }

    /** Lets go of everything: the layout changed, the car took its screen back, or the link ended. */
    fun cancelAll() = grabs.keys.toList().forEach(::cancel)

    private fun cancel(pointer: Int) {
        val grab = grabs.remove(pointer) ?: return
        deliver(PaneTouch(grab.pane, pointer, TouchAction.CANCEL, grab.x, grab.y))
    }
}
