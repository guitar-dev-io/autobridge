package dev.autobridge.duoscreen.input

import dev.autobridge.duoscreen.layout.DuoScreenLayout
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Bounds
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Rect
import dev.autobridge.duoscreen.layout.DuoScreenPaneSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

private class RecordingPort : DuoScreenInputPort {
    val taps = mutableListOf<Triple<Int, Int, Int>>()
    val scrolls = mutableListOf<Triple<Int, Int, Int>>()
    val selections = mutableListOf<Int?>()
    val rectChanges = mutableListOf<Pair<Int, Rect>>()
    val grabs = mutableListOf<DuoScreenLayout.Divider?>()
    val swapTargets = mutableListOf<Int?>()
    val swaps = mutableListOf<Pair<Int, Int>>()

    override fun onPanesSwapped(first: Int, second: Int) {
        swaps += first to second
    }

    override fun onSwapTargetChanged(paneId: Int?) {
        swapTargets += paneId
    }

    override fun onDividerGrabbed(divider: DuoScreenLayout.Divider?) {
        grabs += divider
    }

    override fun forwardTap(paneId: Int, localX: Int, localY: Int) {
        taps += Triple(paneId, localX, localY)
    }

    override fun forwardScroll(paneId: Int, dx: Int, dy: Int) {
        scrolls += Triple(paneId, dx, dy)
    }

    val scales = mutableListOf<List<Any>>()

    override fun forwardScale(paneId: Int, localX: Int, localY: Int, factor: Float) {
        scales += listOf(paneId, localX, localY, factor)
    }

    val focused = mutableListOf<Int>()

    override fun onFocusChanged(paneId: Int) {
        focused += paneId
    }

    override fun onSelectionChanged(paneId: Int?) {
        selections += paneId
    }

    override fun onPaneRectChanged(paneId: Int, rect: Rect) {
        rectChanges += paneId to rect
    }
}

class DuoScreenInputRouterTest {
    private val bounds = Bounds(900, 600)
    private lateinit var port: RecordingPort
    private lateinit var router: DuoScreenInputRouter

    @Before fun setUp() {
        port = RecordingPort()
        router = DuoScreenInputRouter(DuoScreenPaneSet.evenColumns(bounds, listOf("a", "b")), bounds, port)
    }

    @Test fun normalModeClickForwardsAPaneLocalTap() {
        router.onClick(500, 10) // inside pane 1 (left=450)
        assertEquals(Triple(1, 50, 10), port.taps.single())
    }

    @Test fun normalModeScrollRoutesToTheLastTouchedPane() {
        router.onClick(10, 10) // touches pane 0
        router.onScroll(5, -5)
        assertEquals(Triple(0, 5, -5), port.scrolls.single())
    }

    @Test fun normalModeScrollBeforeAnyTapGoesToTheLargestPane() {
        router.setRect(1, Rect(300, 0, 600, 600))
        router.setRect(0, Rect(0, 0, 300, 600))
        router.onScroll(5, 5)
        assertEquals(Triple(1, 5, 5), port.scrolls.single())
    }

    @Test fun normalModePinchGoesToThePaneUnderIt() {
        router.onClick(10, 10)
        router.onScale(500, 40, 1.2f)
        assertEquals(listOf(1, 50, 40, 1.2f), port.scales.single())
        // And the drag that follows moves the same pane.
        router.onScroll(3, 0)
        assertEquals(Triple(1, 3, 0), port.scrolls.single())
    }

    @Test fun pressingEitherPaneMakesItActiveBeforeAnyGesture() {
        assertEquals(1, router.press(500, 10)?.id)
        assertEquals(1, router.lastTouchedPaneId)
        assertEquals(0, router.press(10, 10)?.id)
        router.press(20, 20)
        assertEquals(listOf(1, 0), port.focused)
        assertEquals("only the finger itself reaches the app", 0, port.taps.size)
        router.onScroll(0, 9)
        assertEquals(Triple(0, 0, 9), port.scrolls.single())
    }

    @Test fun pressingWhileArrangingChangesNothing() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        assertEquals(null, router.press(500, 10))
        assertEquals(0, port.focused.size)
    }

    @Test fun aPinchThatCrossesTheSeamStaysOnItsPane() {
        router.onScale(500, 40, 1.1f)
        router.onScale(20, 40, 1.1f)
        assertEquals(listOf(1, 0, 40, 1.1f), port.scales.last())
        router.endPinch()
        router.onScale(20, 40, 1.1f)
        assertEquals(listOf(0, 20, 40, 1.1f), port.scales.last())
        assertEquals(listOf(1, 0), port.focused)
    }

    @Test fun aScrollBeforeAnyTapMarksThePaneItMoves() {
        router.setRect(1, Rect(300, 0, 600, 600))
        router.setRect(0, Rect(0, 0, 300, 600))
        router.onScroll(5, 5)
        assertEquals(listOf(1), port.focused)
    }

    @Test fun aZoomButtonZoomsTheMiddleOfThePaneInUse() {
        router.onClick(500, 10)
        router.onScale(-1, -1, 2f)
        assertEquals(listOf(1, 225, 300, 2f), port.scales.single())
    }

    @Test fun aTapJustOutsideAPaneStillLandsOnIt() {
        router.setRect(0, Rect(0, 0, 400, 600))
        router.onClick(410, 20)
        assertEquals(Triple(0, 399, 20), port.taps.single())
        router.onClick(430, 20) // 20 short of pane 1, 31 past pane 0
        assertEquals(1, port.taps.last().first)
    }

    @Test fun normalModeClickNeverChangesSelection() {
        router.onClick(10, 10)
        assertEquals(0, port.selections.size)
    }

    @Test fun editModeClickSelectsAndBringsToFront() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        // Well clear of the seam at 450: within DIVIDER_GRAB_PX of it a tap grabs the seam instead.
        router.onClick(700, 10) // pane 1
        assertEquals(1, port.selections.single())
        assertEquals(1, router.panes.panes.last().id) // brought to front
    }

    @Test fun editModeClickNeverForwardsATap() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(10, 10)
        assertEquals(0, port.taps.size)
    }

    @Test fun editModeDragMovesTheSelectedPaneTheWayTheFingerWent() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(10, 10) // selects pane 0, rect (0,0,450,600)
        // A finger dragged right reports a negative scroll distance, and the pane follows it right.
        // Vertical movement is 0 here on purpose: the pane's height already equals bounds.height
        // (evenColumns gives full-height columns), so clamp() leaves no room to move vertically.
        router.onScroll(-30, -100)
        val (id, rect) = port.rectChanges.single()
        assertEquals(0, id)
        assertEquals(Rect(30, 0, 450, 600), rect)
    }

    @Test fun editModeDragWithNoSelectionDoesNothing() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onScroll(-30, -10)
        assertEquals(0, port.rectChanges.size)
    }

    @Test fun editModePinchResizesAroundTheFocusPoint() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(10, 10) // selects pane 0, rect (0,0,450,600)
        router.onScale(0, 0, 2f)
        val (id, rect) = port.rectChanges.single()
        assertEquals(0, id)
        assertEquals(900, rect.width) // clamped to bounds.width
    }

    @Test fun switchingBackToNormalClearsSelection() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(10, 10)
        port.selections.clear()
        router.setMode(DuoScreenInputRouter.Mode.NORMAL)
        assertNull(port.selections.single())
    }

    @Test fun flingInNormalModeIsDampedBeforeForwarding() {
        router.onClick(10, 10) // touches pane 0
        router.onFling(80, -160)
        assertEquals(Triple(0, 10, -20), port.scrolls.single())
    }

    // --- dragging the seam between two panes ---

    @Test fun editModeClickOnTheSeamGrabsItInsteadOfSelectingAPane() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(455, 300) // the seam sits at x=450; 5px is well inside the grab margin
        val grabbed = port.grabs.single()!!
        assertEquals(0, grabbed.first)
        assertEquals(1, grabbed.second)
        assertEquals(DuoScreenLayout.Axis.VERTICAL, grabbed.axis)
        assertNull(port.selections.single())
    }

    @Test fun normalModeClickOnTheSeamStillForwardsATap() {
        router.onClick(455, 300)
        assertEquals(0, port.grabs.size)
        assertEquals(1, port.taps.size)
    }

    @Test fun editModeDragOnAGrabbedSeamResizesBothNeighbours() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(455, 300)
        router.onScroll(-50, 0) // finger dragged right
        assertEquals(2, port.rectChanges.size)
        assertEquals(Rect(0, 0, 500, 600), port.rectChanges[0].second)
        assertEquals(Rect(500, 0, 400, 600), port.rectChanges[1].second)
    }

    @Test fun draggingASeamNeverShrinksAPaneBelowTheMinimum() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(455, 300)
        router.onScroll(-10_000, 0) // all the way right
        // 20% of 900 = 180px is the floor for the pane being squeezed.
        assertEquals(Rect(720, 0, 180, 600), port.rectChanges.last().second)
    }

    @Test fun aSecondDragFollowsTheSeamToItsNewPosition() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(455, 300)
        router.onScroll(-50, 0)
        router.onScroll(-50, 0)
        assertEquals(Rect(0, 0, 550, 600), port.rectChanges[2].second)
        assertEquals(550, port.grabs.last()!!.position)
    }

    @Test fun aDragAlongAVerticalSeamMovesNothing() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(455, 300)
        router.onScroll(0, -120)
        assertEquals(0, port.rectChanges.size)
    }

    @Test fun tappingAPaneAfterwardsLetsTheSeamGo() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(455, 300)
        router.onClick(100, 300) // well clear of the seam
        assertNull(port.grabs.last())
        assertEquals(0, router.panes.panes.last().id)
    }

    @Test fun leavingEditModeLetsTheSeamGo() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(455, 300)
        router.setMode(DuoScreenInputRouter.Mode.NORMAL)
        assertNull(port.grabs.last())
        assertNull(router.divider)
    }

    @Test fun setRectAppliesAPresetRectAndReleasesTheSeam() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(455, 300)
        router.setRect(0, Rect(0, 0, 585, 600))
        assertNull(port.grabs.last())
        assertEquals(0 to Rect(0, 0, 585, 600), port.rectChanges.single())
    }

    // ----- drag a pane onto another to swap -----

    private fun selectInEdit(x: Int, y: Int) {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(x, y)
    }

    @Test fun draggingAPaneOverAnotherMarksItAsTheSwapTarget() {
        selectInEdit(100, 10) // pane 0, the left half
        router.onScroll(-450, 0) // finger moves right by half the width
        assertEquals(1, router.swapTargetId)
        assertEquals(1, port.swapTargets.last())
    }

    @Test fun lettingGoOverAnotherPaneSwapsPlacesAndSizes() {
        val left = router.panes.pane(0)!!.rect
        val right = router.panes.pane(1)!!.rect
        selectInEdit(100, 10)
        router.onScroll(-450, 0)
        assertEquals(0 to 1, router.endDrag())
        assertEquals(right, router.panes.pane(0)!!.rect)
        assertEquals(left, router.panes.pane(1)!!.rect)
        assertNull(router.swapTargetId)
        // The apps stay with their panes: only the places moved.
        assertEquals("a", router.panes.pane(0)!!.packageName)
    }

    @Test fun lettingGoOverNoOtherPaneLeavesTheMove() {
        selectInEdit(100, 10)
        router.onScroll(-20, 0) // a nudge: the centre stays over its own place
        val moved = router.panes.pane(0)!!.rect
        assertNull(router.endDrag())
        assertEquals(moved, router.panes.pane(0)!!.rect)
    }

    @Test fun leavingArrangeModeDropsTheDragWithoutSwapping() {
        val left = router.panes.pane(0)!!.rect
        selectInEdit(100, 10)
        router.onScroll(-450, 0)
        router.setMode(DuoScreenInputRouter.Mode.NORMAL)
        assertNull(router.endDrag())
        assertNull(router.swapTargetId)
        assertEquals(false, router.panes.pane(1)!!.rect == left)
    }

    @Test fun inArrangeATapOnAnotherCardSwapsWithTheChosenOne() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        val left = router.panes.pane(0)!!.rect
        val right = router.panes.pane(1)!!.rect
        router.onClick(100, 300) // choose pane 0
        router.onClick(800, 300) // tap pane 1
        assertEquals(listOf(0 to 1), port.swaps)
        assertEquals(right, router.panes.pane(0)!!.rect)
        assertEquals(left, router.panes.pane(1)!!.rect)
        assertNull(router.selectedPaneId)
    }

    @Test fun aTapOnTheChosenCardAgainDoesNotSwap() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(100, 300)
        router.onClick(120, 320)
        assertEquals(0, port.swaps.size)
        assertEquals(0, router.selectedPaneId)
    }

    @Test fun inArrangeACardTapNearTheSeamChoosesTheCardNotTheSeam() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        // 50 px from the seam at 450: inside the normal-mode grab zone, outside Arrange's.
        router.onClick(400, 300)
        assertEquals(0, router.selectedPaneId)
        assertNull(router.divider)
    }

    @Test fun inArrangeATapRightOnTheSeamStillGrabsIt() {
        router.setMode(DuoScreenInputRouter.Mode.EDIT)
        router.onClick(452, 300)
        assertEquals(true, router.divider != null)
    }
}
