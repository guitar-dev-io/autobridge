package dev.autobridge.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HeadingTest {
    /** The matrix of a phone whose x, y and z axes point along these east, north, up directions. */
    private fun phone(x: List<Int>, y: List<Int>, z: List<Int>) =
        FloatArray(9) { i -> listOf(x, y, z)[i % 3][i / 3].toFloat() }

    @Test fun aFlatPhonePointsWhereItsTopDoes() {
        assertEquals(0f, Heading.facing(phone(listOf(1, 0, 0), listOf(0, 1, 0), listOf(0, 0, 1)), 0)!!, 0.01f)
        assertEquals(90f, Heading.facing(phone(listOf(0, -1, 0), listOf(1, 0, 0), listOf(0, 0, 1)), 0)!!, 0.01f)
    }

    @Test fun aMountedPhonePointsAwayFromTheDriverInAnyRotation() {
        // Upright, its back to the north: the screen (z) faces south.
        assertEquals(0f, Heading.facing(phone(listOf(1, 0, 0), listOf(0, 0, 1), listOf(0, -1, 0)), 0)!!, 0.01f)
        // The same on its right-hand side: x points down, y east, and the picture's top is -x.
        assertEquals(0f, Heading.facing(phone(listOf(0, 0, -1), listOf(1, 0, 0), listOf(0, -1, 0)), 1)!!, 0.01f)
    }

    @Test fun noDirectionIsBetterThanAWrongOne() {
        // Top to the north and the screen's back to the south cancel out: leaning far over.
        assertNull(Heading.facing(floatArrayOf(1f, 0f, 0f, 0f, 0.5f, 0.5f, 0f, 0f, 0f), 0))
    }

    @Test fun headingsAreWrittenWithTheirPoint() {
        assertEquals("NE 47", GaugeFormat.text(Gauge.COMPASS, 47f, false))
        assertEquals("N 0", GaugeFormat.text(Gauge.COMPASS, 359.8f, true))
        assertEquals("NW 316", GaugeFormat.text(Gauge.COMPASS, 316f, false))
    }

    @Test fun smoothingGoesTheShortWayRound() {
        assertEquals(0f, Heading.approach(350f, 10f, 0.5f), 0.01f)
        assertEquals(355f, Heading.approach(5f, 345f, 0.5f), 0.01f)
    }
}
