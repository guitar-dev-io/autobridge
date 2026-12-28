package dev.autobridge.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NavSlotTest {
    private val wide = NavRect(0, 0, 800, 480)

    @Test fun offLeavesTheSurfaceAlone() {
        val split = NavSlot.split(wide, NavPosition.OFF, NavSize.HALF)
        assertNull(split.widget)
        assertEquals(wide, split.rest)
    }

    @Test fun sidesShareTheWidthWithoutGapOrOverlap() {
        for (size in listOf(NavSize.COMPACT, NavSize.THIRD, NavSize.HALF)) {
            val left = NavSlot.split(wide, NavPosition.LEFT, size)
            assertEquals(left.widget!!.right, left.rest.left)
            assertEquals(800, left.widget!!.width + left.rest.width)
            val right = NavSlot.split(wide, NavPosition.RIGHT, size)
            assertEquals(right.rest.right, right.widget!!.left)
        }
    }

    @Test fun aSideColumnOnAPortraitSurfaceBecomesABand() {
        val split = NavSlot.split(NavRect(0, 0, 600, 1000), NavPosition.LEFT, NavSize.HALF)
        assertEquals(600, split.widget!!.width)
        assertEquals(split.widget!!.bottom, split.rest.top)
    }

    @Test fun fullTakesEverything() {
        assertEquals(wide, NavSlot.split(wide, NavPosition.RIGHT, NavSize.FULL).widget)
    }

    @Test fun theMapGetsWhatTheCardLeaves() {
        val panel = NavRect(10, 20, 301, 501)
        val (card, map) = NavSlot.withMap(panel, 0.45f)
        assertEquals(panel.top, card.top)
        assertEquals(card.bottom, map.top)
        assertEquals(panel.bottom, map.bottom)
        assertEquals(listOf(panel.left, panel.width), listOf(map.left, map.width))
        assertEquals(225, card.height)
    }

    @Test fun inABandTheMapIsBesideTheCard() {
        val panel = NavRect(8, 92, 1176, 223)
        val (card, map) = NavSlot.withMap(panel, 0.4f)
        assertEquals(panel.height, card.height)
        assertEquals(panel.height, map.height)
        assertEquals(card.right, map.left)
        assertEquals(panel.right, map.right)
        assertEquals(588, card.width)
    }
}
