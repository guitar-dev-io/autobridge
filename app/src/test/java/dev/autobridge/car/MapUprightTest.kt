package dev.autobridge.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapUprightTest {
    /** A 610 x 1080 car screen whose buttons take the left 125 and, while shown, the right 85. */
    private val area = MenuBox(125f, 10f, 525f, 975f)
    private fun boxes(right: Boolean) = MapHomeLayout(area, area).overlay(1f, 1f).upright(610f, area, 1f, right)

    @Test
    fun `the turn is centred across the top`() {
        val turn = boxes(false).turn
        assertEquals(turn.left, 610f - turn.right, 0.01f)
        assertTrue(turn.width > area.width)
    }

    @Test
    fun `the lower cards keep clear of the buttons on either side`() {
        assertTrue(boxes(false).low >= area.left)
        assertTrue(610f - boxes(true).low <= area.right)
    }
}
