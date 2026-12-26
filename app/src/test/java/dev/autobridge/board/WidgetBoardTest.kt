package dev.autobridge.board

import dev.autobridge.board.WidgetBoard.Companion.COLUMNS
import dev.autobridge.board.WidgetBoard.Companion.ROWS
import dev.autobridge.obd.Gauge
import dev.autobridge.obd.Zone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetBoardTest {

    private fun sound(board: WidgetBoard) {
        board.widgets.forEachIndexed { i, a ->
            assertTrue("$a off the board", a.x >= 0 && a.y >= 0 && a.x + a.w <= COLUMNS && a.y + a.h <= ROWS)
            assertTrue("$a too small", a.w >= a.type.minW && a.h >= a.type.minH)
            board.widgets.drop(i + 1).forEach { b -> assertTrue("$a over $b", !a.overlaps(b)) }
        }
    }

    private val two = WidgetBoard(
        listOf(BoardWidget(WidgetType.CLOCK, 0, 0, 2, 2), BoardWidget(WidgetType.SPEED, 4, 0, 2, 2))
    )

    @Test
    fun defaultBoardIsSoundAndSurvivesSaving() {
        sound(WidgetBoard.DEFAULT)
        assertEquals(WidgetBoard.DEFAULT, WidgetBoard.decode(WidgetBoard.DEFAULT.encode()))
    }

    @Test
    fun nothingSavedOrUnreadableIsTheDefault_butAnEmptiedBoardStaysEmpty() {
        assertEquals(WidgetBoard.DEFAULT, WidgetBoard.decode(null))
        assertEquals(WidgetBoard.DEFAULT, WidgetBoard.decode("garbage"))
        assertEquals(WidgetBoard(), WidgetBoard.decode(WidgetBoard().encode()))
    }

    @Test
    fun badEntriesAreLeftOutOnTheirOwn() {
        val board = WidgetBoard.decode(
            "v1;CLOCK@0,0,2,2;NOPE@2,0,2,2;SPEED@1,1,2,2;SPEED@7,0,2,2;GAUGE@4,0,2,2;GAUGE@4,0,2,2=rpm;FUEL@0,x,2,1"
        )
        assertEquals(
            listOf(BoardWidget(WidgetType.CLOCK, 0, 0, 2, 2), BoardWidget(WidgetType.GAUGE, 4, 0, 2, 2, "rpm")),
            board.widgets
        )
    }

    @Test
    fun moveStaysOnTheBoard() {
        val moved = two.move(0, -3, 99)!!
        assertEquals(0, moved.widgets[0].x)
        assertEquals(ROWS - 2, moved.widgets[0].y)
        sound(moved)
    }

    @Test
    fun droppingOnOneOfTheSameSizeSwaps() {
        val swapped = two.move(0, 4, 0)!!
        assertEquals(4, swapped.widgets[0].x)
        assertEquals(0, swapped.widgets[1].x)
        sound(swapped)
    }

    @Test
    fun moveIsRefusedOntoAnotherSize() {
        val board = WidgetBoard(
            listOf(BoardWidget(WidgetType.CLOCK, 0, 0, 2, 2), BoardWidget(WidgetType.NOW_PLAYING, 2, 0, 4, 3))
        )
        assertNull(board.move(0, 3, 0))
    }

    @Test
    fun resizeKeepsMinimumAndBoard_andIsRefusedIntoANeighbour() {
        assertEquals(BoardWidget(WidgetType.CLOCK, 0, 0, 2, 1), two.resize(0, 0, 0)!!.widgets[0])
        assertEquals(4, two.resize(0, 4, 2)!!.widgets[0].w)
        assertNull(two.resize(0, 5, 2))
        val wide = two.resize(1, 99, 99)!!
        assertEquals(COLUMNS - 4, wide.widgets[1].w)
        assertEquals(ROWS, wide.widgets[1].h)
    }

    @Test
    fun addFillsTheBoardThenRefuses() {
        var board = WidgetBoard()
        var added = 0
        while (true) {
            board = board.add(WidgetType.SHORTCUT, "TV") ?: break
            sound(board)
            added++
        }
        // Usual size 2x1 first, then 1x1 wherever that leaves a hole.
        assertEquals(COLUMNS * ROWS / 2, added)
        assertNull(board.add(WidgetType.CLOCK))
        assertNotNull(board.remove(0).add(WidgetType.SHORTCUT, "TV"))
    }

    @Test
    fun aWidgetThatNeedsAParameterIsNotAddedWithoutOne() {
        assertNull(WidgetBoard().add(WidgetType.GAUGE))
        assertNull(WidgetBoard().add(WidgetType.SHORTCUT, "a;b"))
    }

    @Test
    fun rectsTileTheAreaOnBothHeadUnitSizes() {
        for ((w, h) in listOf(800f to 480f, 1280f to 720f)) {
            val area = BoardRect(0f, 0f, w, h)
            val covered = WidgetBoard.DEFAULT.widgets.sumOf {
                val r = WidgetBoard.rect(area, it)
                assertTrue(r.left >= 0f && r.right <= w && r.top >= 0f && r.bottom <= h)
                (r.width * r.height).toDouble()
            }
            assertEquals((w * h).toDouble(), covered, 1.0)
        }
    }

    private fun alertsFor(vararg readings: Pair<Gauge, Float>): List<Gauge> {
        val values = readings.toMap()
        // 100 and up is a danger, and so is a battery under 12.5 V.
        return BoardAlerts.gauges(values.keys.toList(), values::get) { gauge, value ->
            if (if (gauge == Gauge.BATTERY) value < 12.5f else value >= 100f) Zone.DANGER else Zone.NORMAL
        }
    }

    @Test
    fun noWarningWhileAllIsWell() {
        assertEquals(emptyList<Gauge>(), alertsFor(Gauge.COOLANT to 90f, Gauge.FUEL_LEVEL to 50f, Gauge.BATTERY to 14.1f))
    }

    @Test
    fun speedAndRevsNeverWarn() {
        assertEquals(emptyList<Gauge>(), alertsFor(Gauge.SPEED to 180f, Gauge.RPM to 6500f))
    }

    @Test
    fun batteryWarnsOnlyWithTheEngineRunning() {
        assertEquals(emptyList<Gauge>(), alertsFor(Gauge.BATTERY to 12.2f))
        assertEquals(emptyList<Gauge>(), alertsFor(Gauge.BATTERY to 12.2f, Gauge.RPM to 0f))
        assertEquals(listOf(Gauge.BATTERY), alertsFor(Gauge.BATTERY to 12.2f, Gauge.RPM to 800f))
    }

    @Test
    fun temperaturesComeFirstAndFuelLast() {
        assertEquals(
            listOf(Gauge.COOLANT, Gauge.INTAKE, Gauge.FUEL_LEVEL),
            alertsFor(Gauge.FUEL_LEVEL to 12f, Gauge.INTAKE to 120f, Gauge.COOLANT to 112f)
        )
    }

    @Test
    fun theWarningBarTakesRoomOnlyWhenShown() {
        val area = BoardRect(0f, 0f, 800f, 480f)
        assertEquals(null to area, BoardAlerts.split(area, 1f, false))
        val (bar, rest) = BoardAlerts.split(area, 1f, true)
        assertEquals(bar!!.bottom, rest.top, 0f)
        assertEquals(area.bottom, rest.bottom, 0f)
    }

    @Test
    fun nowPlayingButtonsStayInsideTheSmallestCardWithoutOverlapping() {
        val area = BoardRect(0f, 0f, 800f, 400f)
        val widget = BoardWidget(WidgetType.NOW_PLAYING, 0, 0, WidgetType.NOW_PLAYING.minW, WidgetType.NOW_PLAYING.minH)
        val card = WidgetBoard.rect(area, widget)
        val buttons = NowPlayingButtons.rects(card, 1f).values.sortedBy { it.left }
        buttons.forEach { assertTrue(it.left >= card.left && it.right <= card.right && it.bottom <= card.bottom) }
        buttons.zipWithNext().forEach { (a, b) -> assertTrue(a.right <= b.left) }
    }
}
