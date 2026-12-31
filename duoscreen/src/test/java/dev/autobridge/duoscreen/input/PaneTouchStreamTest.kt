package dev.autobridge.duoscreen.input

import dev.autobridge.duoscreen.input.PaneTouchStream.Point
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Rect
import dev.autobridge.duoscreen.layout.DuoScreenPane
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaneTouchStreamTest {
    private val left = DuoScreenPane(0, "a", Rect(0, 0, 400, 600))
    private val right = DuoScreenPane(1, "b", Rect(410, 0, 900, 600))
    private val stream = PaneTouchStream()

    @Test fun aDragAcrossTheSeamStaysWithThePaneItBeganOnFromEitherSide() {
        stream.down(0, 380, 100, left)
        assertEquals(Point(0, 0, 399, 120), stream.move(0, 700, 120))
        assertEquals(0, stream.up(0, 850, 130)!!.at.paneId)

        assertEquals(Point(1, 0, 10, 100), stream.down(0, 420, 100, right))
        assertEquals(Point(1, 0, 0, 120), stream.move(0, 50, 120))
        assertEquals(1, stream.up(0, 20, 130)!!.at.paneId)
        assertTrue(stream.isEmpty)
    }

    @Test fun twoFingersOnOnePaneAreOneGestureUntilTheLastLifts() {
        stream.down(0, 500, 100, right)
        stream.down(1, 600, 200, right)
        assertFalse(stream.up(0, 500, 100)!!.last)
        val lift = stream.up(1, 600, 200)!!
        assertTrue(lift.last)
        assertEquals(Point(1, 1, 190, 200), lift.at)
    }

    @Test fun aFingerOnEachPaneStaysOnItsOwn() {
        stream.down(0, 100, 100, left)
        stream.down(1, 500, 100, right)
        assertEquals(0, stream.move(0, 600, 100)!!.paneId)
        assertEquals(1, stream.move(1, 200, 100)!!.paneId)
        assertTrue(stream.up(0, 600, 100)!!.last)
        assertTrue(stream.touches(1))
    }

    @Test fun onlyAFingerThatStayedPutIsATap() {
        stream.down(0, 100, 100, left)
        assertTrue(stream.up(0, 104, 97)!!.tap)
        stream.down(0, 100, 100, left)
        stream.move(0, 200, 100)
        assertFalse("came back to where it started", stream.up(0, 100, 100)!!.tap)
    }

    @Test fun fingersOnNoPaneAreNobodys() {
        assertNull(stream.move(3, 1, 1))
        assertNull(stream.up(3, 1, 1))
    }
}
