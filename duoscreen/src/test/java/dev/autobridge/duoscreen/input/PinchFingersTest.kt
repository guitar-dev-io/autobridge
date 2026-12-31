package dev.autobridge.duoscreen.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PinchFingersTest {
    private fun PinchFingers.inside() = points().toList().all { (px, py) -> px in 0 until width && py in 0 until height }

    @Test fun fingersSpreadByTheFactorAlongTheLongerSide() {
        val start = PinchFingers.start(200, 400, 400, 800, 1.5f)
        val next = start.step(200, 400, 1.5f)!!
        assertEquals(start.half * 1.5f, next.half, 0.01f)
        assertEquals(200, next.points().first.first)
        assertTrue(PinchFingers.start(400, 200, 800, 400, 1.5f).points().let { it.first.second == it.second.second })
    }

    @Test fun theFingersFollowThePinchAcrossThePane() {
        val start = PinchFingers.start(200, 400, 400, 800, 1.01f)
        assertEquals(240 to 430, start.step(240, 430, 1f)!!.let { it.x.toInt() to it.y.toInt() })
    }

    @Test fun nothingLeavesTheDisplayEvenInACorner() {
        listOf(0.5f, 0.9f, 1.1f, 2f).forEach { factor ->
            listOf(0 to 0, 399 to 799, 200 to 400).forEach { (x, y) ->
                var fingers = PinchFingers.start(x, y, 400, 800, factor)
                assertTrue(fingers.inside())
                assertNotNull("$factor at $x,$y", fingers.step(x, y, if (factor > 1f) 1.2f else 0.8f))
                repeat(50) { fingers.step(x, y, factor)?.let { fingers = it } }
                assertTrue(fingers.inside())
                assertNull(fingers.step(x, y, if (factor > 1f) 20f else 0.01f))
                assertTrue(fingers.furthest(factor).inside())
            }
        }
    }
}
