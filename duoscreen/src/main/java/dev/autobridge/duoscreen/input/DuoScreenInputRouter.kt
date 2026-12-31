package dev.autobridge.duoscreen.input

import dev.autobridge.duoscreen.layout.DuoScreenLayout
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Axis
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Bounds
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Divider
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Rect
import dev.autobridge.duoscreen.layout.DuoScreenPane
import dev.autobridge.duoscreen.layout.DuoScreenPaneSet

/**
 * Where a routed touch or a layout change actually goes. Kept separate from
 * [DuoScreenShizukuBackend] so this router has no Android/Shizuku dependency and runs on the JVM;
 * [dev.autobridge.duoscreen.car.DuoScreenScreen] is the real implementation, mapping pane ids to
 * VirtualDisplay ids and calling the Shizuku backend.
 */
interface DuoScreenInputPort {
    /** Coordinates are pane-local (already offset by the pane's rect), matching what a VirtualDisplay-hosted app expects. */
    fun forwardTap(paneId: Int, localX: Int, localY: Int)
    fun forwardScroll(paneId: Int, dx: Int, dy: Int)

    /**
     * The host's fling, the end of a swipe. By default a damped scroll, as before; the controller
     * instead lets go of the drag the scrolls built, so the app sees a real release with the
     * finger's own speed.
     */
    fun forwardFling(paneId: Int, velocityX: Int, velocityY: Int) = forwardScroll(paneId, velocityX / 8, velocityY / 8)

    /** One step of a pinch over a pane, about a pane-local point. */
    fun forwardScale(paneId: Int, localX: Int, localY: Int, factor: Float) = Unit
    fun onSelectionChanged(paneId: Int?)

    /** Another pane became the active one, from a touch of any kind. */
    fun onFocusChanged(paneId: Int) = Unit
    fun onPaneRectChanged(paneId: Int, rect: Rect)

    /** The seam the next drag will move, or null once it is let go. Drawn as the grab affordance. */
    fun onDividerGrabbed(divider: Divider?)

    /**
     * The pane a dragged pane would trade places with if it were let go now, or null. Drawn as an
     * outline on that pane, so the driver sees the swap before it happens.
     */
    fun onSwapTargetChanged(paneId: Int?) = Unit

    /** Two panes traded places from a tap in Arrange mode ([first] was the selected one). */
    fun onPanesSwapped(first: Int, second: Int) = Unit
}

/**
 * Normal mode forwards touches to the pane they land on, which becomes the active one. A host that
 * hands over real touches asks [press] as the finger goes down, so any gesture makes its pane active.
 * androidx.car.app's onScroll/onFling carry no position and it reports no finger-down (see
 * SurfaceCallback), so on that route a drag can only go to the pane last tapped or pinched.
 * Edit ("จัดหน้าจอ") mode repurposes the same gestures: tap selects a pane and brings it to front,
 * drag moves the selected pane, pinch resizes it around the focus point.
 *
 * A pane dragged until its centre sits over another pane, and let go there, swaps with it: each
 * takes the other's place and size, keeping its own app — the drag-and-drop counterpart of the
 * Swap button. Let go anywhere else and it stays where it was dragged, as before. The host gives
 * no finger-up, so "let go" is [endDrag], which the controller calls once the drag has rested.
 *
 * Dragging the seam between two panes — the one gesture that resizes both at once, and the one a
 * driver expects from a split view — is the same two steps: a tap within
 * [DuoScreenLayout.DIVIDER_GRAB_PX] of a seam grabs it instead of selecting a pane, and the drags
 * that follow slide it. It has to be a grab-then-drag rather than a single drag because the host
 * reports a scroll as a bare distance with no position (SurfaceCallback again), so the tap is the
 * only thing that can say *which* seam is being dragged.
 */
class DuoScreenInputRouter(
    initialPanes: DuoScreenPaneSet,
    bounds: Bounds,
    private val port: DuoScreenInputPort
) {
    /** What drags and resizes are clamped to; follows the surface when the car resizes it. */
    var bounds: Bounds = bounds
        internal set

    enum class Mode { NORMAL, EDIT }

    private companion object {
        /** How far outside a pane a tap still counts as on it. */
        const val NEAR_PX = 24
    }

    var mode: Mode = Mode.NORMAL
        private set

    var panes: DuoScreenPaneSet = initialPanes
        private set

    /** The pane plain taps and scrolls go to: the one marked as focused on the car screen. */
    var lastTouchedPaneId: Int? = null
        private set

    /**
     * The pane a pinch began on. Its later steps stay there although the point between the fingers
     * may cross the seam; let go by [endPinch], as the host does not say when a pinch ends.
     */
    private var pinchPaneId: Int? = null

    /** The pane edit mode acts on, outlined on the car screen. */
    var selectedPaneId: Int? = null
        private set

    private var grabbedDivider: Divider? = null

    /** Where the pane being dragged started, so a swap can hand that place to the other pane. */
    private var dragOrigin: Rect? = null

    /** The pane the dragged one would swap with if let go now. */
    var swapTargetId: Int? = null
        private set

    /** A pane is being dragged in edit mode and has not been let go. */
    val isDraggingPane: Boolean get() = dragOrigin != null

    /** The seam the next drag moves, for callers that want to show what is grabbed. */
    val divider: Divider? get() = grabbedDivider

    fun setMode(newMode: Mode) {
        if (mode == newMode) return
        mode = newMode
        pinchPaneId = null
        if (newMode == Mode.NORMAL) {
            cancelDrag()
            releaseDivider()
            if (selectedPaneId != null) {
                selectedPaneId = null
                port.onSelectionChanged(null)
            }
        }
    }

    /**
     * Grabs [seam] so the drags that follow slide it, in either mode: the control bar's grip is
     * the seam's handle in normal use too, not only while arranging. A tap anywhere else lets go.
     */
    fun grabDivider(seam: Divider) {
        cancelDrag()
        grabbedDivider = seam
        if (selectedPaneId != null) {
            selectedPaneId = null
            port.onSelectionChanged(null)
        }
        port.onDividerGrabbed(seam)
    }

    /** Lets go of a seam grabbed with [grabDivider], when the toolbar that grabbed it closes. */
    fun releaseGrab() = releaseDivider()

    /** The seams of the current arrangement, as wide apart as the control bar allows. */
    fun dividers(): List<Divider> = panes.dividers(bounds.seamTolerance)

    /** The pane a touch at this point is for, or null off the panes and while arranging. */
    fun paneFor(x: Int, y: Int): DuoScreenPane? =
        if (mode == Mode.NORMAL) panes.paneAt(x, y) ?: paneBeside(x, y) else null

    /**
     * A finger went down here: its pane becomes the active one before anything is known about the
     * gesture. Returns that pane, or null when the touch is for none.
     */
    fun press(x: Int, y: Int): DuoScreenPane? {
        val pane = paneFor(x, y) ?: return null
        releaseDivider()
        cancelDrag()
        pinchPaneId = null
        focus(pane.id)
        return pane
    }

    fun endPinch() {
        pinchPaneId = null
    }

    private fun focus(paneId: Int) {
        if (lastTouchedPaneId == paneId) return
        lastTouchedPaneId = paneId
        port.onFocusChanged(paneId)
    }

    fun onClick(x: Int, y: Int) {
        pinchPaneId = null
        if (mode == Mode.NORMAL) releaseDivider()
        // A tap starts a new gesture: a drag that was never let go ends where it is.
        cancelDrag()
        if (mode == Mode.EDIT) {
            // Arrange mode draws a grip on the seam to take hold of, so a tap on a pane's card
            // must not be taken for the seam: the wide normal-mode zone covered a quarter of a
            // stacked layout and turned card drags into seam drags.
            val seam = panes.dividerAt(x, y, grabPx = DuoScreenLayout.ARRANGE_GRAB_PX, tolerance = bounds.seamTolerance)
            if (seam != null) {
                grabbedDivider = seam
                // A grabbed seam owns the drag, so nothing stays selected underneath it.
                selectedPaneId = null
                port.onSelectionChanged(null)
                port.onDividerGrabbed(seam)
                return
            }
        }
        val pane = (if (mode == Mode.NORMAL) paneFor(x, y) else panes.paneAt(x, y)) ?: return
        when (mode) {
            Mode.NORMAL -> {
                focus(pane.id)
                port.forwardTap(
                    pane.id,
                    (x - pane.rect.left).coerceIn(0, pane.rect.width - 1),
                    (y - pane.rect.top).coerceIn(0, pane.rect.height - 1)
                )
            }
            Mode.EDIT -> {
                releaseDivider()
                // A pane already chosen, then a tap on another: the two trade places. A car host
                // reports a drag with no starting point, so a second tap is the sure way to say
                // "this one goes there"; dragging the card over still works as well.
                val chosen = selectedPaneId?.let(panes::pane)
                if (chosen != null && chosen.id != pane.id) {
                    panes = panes.withRect(chosen.id, pane.rect).withRect(pane.id, chosen.rect)
                    port.onPaneRectChanged(chosen.id, pane.rect)
                    port.onPaneRectChanged(pane.id, chosen.rect)
                    selectedPaneId = null
                    port.onSelectionChanged(null)
                    port.onPanesSwapped(chosen.id, pane.id)
                    return
                }
                selectedPaneId = pane.id
                panes = panes.bringToFront(pane.id)
                port.onSelectionChanged(pane.id)
            }
        }
    }

    /**
     * Replaces a pane's rect outright, for a layout applied from outside the gesture stream (a
     * preset). The rect is clamped to [bounds] like any dragged one, and a grabbed seam is let go
     * because the arrangement it referred to no longer exists.
     */
    fun setRect(paneId: Int, rect: Rect) {
        if (panes.pane(paneId) == null) return
        cancelDrag()
        releaseDivider()
        val clamped = DuoScreenLayout.clamp(rect, bounds)
        panes = panes.withRect(paneId, clamped)
        port.onPaneRectChanged(paneId, clamped)
    }

    /** Points a pane at another app, for a choice made on the phone while the session is live. */
    fun setPackage(paneId: Int, packageName: String?) {
        panes = panes.withPackage(paneId, packageName)
    }

    /** Raises a pane in the set's z-order without selecting it, for a layout applied from outside. */
    fun bringToFront(paneId: Int) {
        panes = panes.bringToFront(paneId)
    }

    private fun releaseDivider() {
        if (grabbedDivider == null) return
        grabbedDivider = null
        port.onDividerGrabbed(null)
    }

    /**
     * [dx]/[dy] are the distance *scrolled*, the host's own convention (SurfaceCallback, and
     * GestureDetector before it): the finger moving right reports a negative dx. Normal mode
     * forwards that as-is; edit mode negates it, because a pane or a seam being dragged has to
     * travel the way the finger went, not the way the content would have.
     */
    fun onScroll(dx: Int, dy: Int) {
        // A seam grabbed from the grip owns the drag whatever the mode.
        if (grabbedDivider != null) return dragDivider(-dx, -dy)
        when (mode) {
            Mode.NORMAL -> {
                val id = scrollPaneId() ?: return
                focus(id)
                port.forwardScroll(id, dx, dy)
            }
            Mode.EDIT -> dragOrMove(-dx, -dy)
        }
    }

    /**
     * Same /8 damping MirrorCarScreen already applies to onFling before treating it as a scroll.
     *
     * A fling's velocity points the way the finger went — the opposite sense to [onScroll]'s
     * distance — so edit mode uses it as the drag delta directly. Normal mode keeps forwarding it
     * as a scroll distance, exactly as MirrorCarScreen does.
     */
    fun onFling(velocityX: Int, velocityY: Int) {
        if (grabbedDivider != null) return dragDivider(velocityX / 8, velocityY / 8)
        if (mode == Mode.NORMAL) {
            val id = scrollPaneId() ?: return
            focus(id)
            port.forwardFling(id, velocityX, velocityY)
        } else {
            dragOrMove(velocityX / 8, velocityY / 8)
        }
    }

    fun onScale(focusX: Int, focusY: Int, scaleFactor: Float) {
        if (scaleFactor <= 0f || !scaleFactor.isFinite()) return
        if (mode == Mode.NORMAL) {
            // A zoom button reports no point (a negative one): it means the pane in use.
            val pane = pinchPaneId?.let(panes::pane) ?: panes.paneAt(focusX, focusY) ?: scrollPaneId()?.let(panes::pane) ?: return
            val inside = pane.rect.contains(focusX, focusY)
            // A pinch that wandered off its pane stays at the edge it left by; a button has no point.
            val held = pinchPaneId == pane.id && focusX >= 0 && focusY >= 0
            pinchPaneId = pane.id
            focus(pane.id)
            port.forwardScale(
                pane.id,
                if (inside || held) (focusX - pane.rect.left).coerceIn(0, pane.rect.width - 1) else pane.rect.width / 2,
                if (inside || held) (focusY - pane.rect.top).coerceIn(0, pane.rect.height - 1) else pane.rect.height / 2,
                scaleFactor
            )
            return
        }
        val id = selectedPaneId ?: return
        val pane = panes.pane(id) ?: return
        val resized = DuoScreenLayout.resize(pane.rect, focusX, focusY, scaleFactor, bounds)
        panes = panes.withRect(id, resized)
        port.onPaneRectChanged(id, resized)
    }

    /** The pane a drag goes to: the one last touched, before any touch the largest. */
    private fun scrollPaneId(): Int? = lastTouchedPaneId
        ?: panes.panes.maxByOrNull { it.rect.width.toLong() * it.rect.height }?.id

    /** The pane a finger just missed, at its edge or in the seam. */
    private fun paneBeside(x: Int, y: Int) = panes.panes
        .map { pane ->
            val dx = maxOf(pane.rect.left - x, x - (pane.rect.right - 1), 0)
            val dy = maxOf(pane.rect.top - y, y - (pane.rect.bottom - 1), 0)
            pane to maxOf(dx, dy)
        }
        .filter { it.second <= NEAR_PX }.minByOrNull { it.second }?.first

    /** A drag in edit mode slides the grabbed seam if there is one, otherwise the selected pane. */
    private fun dragOrMove(dx: Int, dy: Int) {
        if (grabbedDivider != null) dragDivider(dx, dy) else moveSelected(dx, dy)
    }

    private fun dragDivider(dx: Int, dy: Int) {
        val seam = grabbedDivider ?: return
        val first = panes.pane(seam.first)
        val second = panes.pane(seam.second)
        if (first == null || second == null) {
            releaseDivider()
            return
        }
        val delta = if (seam.axis == Axis.VERTICAL) dx else dy
        if (delta == 0) return
        val (movedFirst, movedSecond) =
            DuoScreenLayout.moveDivider(first.rect, second.rect, delta, seam.axis, bounds)
        if (movedFirst == first.rect && movedSecond == second.rect) return
        panes = panes.withRect(seam.first, movedFirst).withRect(seam.second, movedSecond)
        port.onPaneRectChanged(seam.first, movedFirst)
        port.onPaneRectChanged(seam.second, movedSecond)
        // The seam moved with the panes, so the next drag — and the band drawn under it — follow it.
        grabbedDivider = DuoScreenLayout.dividerBetween(
            seam.first, movedFirst, seam.second, movedSecond, seam.axis, bounds.seamTolerance
        ) ?: seam
        port.onDividerGrabbed(grabbedDivider)
    }

    private fun moveSelected(dx: Int, dy: Int) {
        val id = selectedPaneId ?: return
        val pane = panes.pane(id) ?: return
        if (dragOrigin == null) dragOrigin = pane.rect
        val moved = DuoScreenLayout.move(pane.rect, dx, dy, bounds)
        panes = panes.withRect(id, moved)
        port.onPaneRectChanged(id, moved)
        setSwapTarget(targetUnder(id, moved))
    }

    /**
     * Lets go of the pane being dragged. Over another pane, the two swap — the dragged one takes
     * the other's rect and the other takes the place the drag started from — and the pair is
     * returned; anywhere else the pane stays where it was dragged and this returns null.
     */
    fun endDrag(): Pair<Int, Int>? {
        val origin = dragOrigin ?: return null
        val id = selectedPaneId
        val targetId = swapTargetId
        dragOrigin = null
        setSwapTarget(null)
        if (id == null || targetId == null) return null
        val target = panes.pane(targetId) ?: return null
        panes = panes.withRect(id, target.rect).withRect(targetId, origin)
        port.onPaneRectChanged(id, target.rect)
        port.onPaneRectChanged(targetId, origin)
        return id to targetId
    }

    /** The topmost other pane under the centre of [rect], the one a drop there would swap with. */
    private fun targetUnder(id: Int, rect: Rect): Int? {
        val cx = rect.left + rect.width / 2
        val cy = rect.top + rect.height / 2
        return panes.panes.lastOrNull { it.id != id && it.rect.contains(cx, cy) }?.id
    }

    private fun setSwapTarget(paneId: Int?) {
        if (swapTargetId == paneId) return
        swapTargetId = paneId
        port.onSwapTargetChanged(paneId)
    }

    /** Ends a drag without swapping, for anything that starts a different gesture. */
    private fun cancelDrag() {
        dragOrigin = null
        setSwapTarget(null)
    }
}
