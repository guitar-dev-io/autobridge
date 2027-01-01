package dev.autobridge.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The turn banner over the live map, across the shapes of car screens. */
class MapBannerTest {

    private class Screen(val name: String, val width: Float, val height: Float, val density: Float) {
        val upright = height > width
        val area = MenuBox(0f, 0f, width, height)
        val cards = density * 1.15f * MapHomeLayout.fit(width / density, height / density)
        fun over(near: Boolean, textScale: Float = 1f) =
            MapHomeLayout.over(area, cards, textScale, near, width, upright, right = false)
    }

    private val tall = Screen("tall portrait", 900f, 1440f, 1.5f)
    private val wide = Screen("wide landscape", 1920f, 720f, 1.5f)
    private val small = Screen("small landscape", 800f, 400f, 1f)
    private val pane = Screen("narrow split pane", 320f, 600f, 1f)
    private val short = Screen("short split pane", 600f, 260f, 1f)
    private val screens = listOf(tall, wide, small, pane, short)

    @Test
    fun `the turn is near from five hundred metres`() {
        assertTrue(MapHomeLayout.isNear(0.0))
        assertTrue(MapHomeLayout.isNear(500.0))
        assertFalse(MapHomeLayout.isNear(501.0))
        assertFalse(MapHomeLayout.isNear(null))
    }

    @Test
    fun `the banner stays in the top corner, inside the screen, and grows near the turn`() {
        for (screen in screens) for (textScale in listOf(1f, 1.3f)) {
            val far = screen.over(false, textScale).turn
            val near = screen.over(true, textScale).turn
            for (turn in listOf(far, near)) {
                assertTrue(screen.name, turn.left >= 0f && turn.left <= 12f * screen.cards)
                assertTrue(screen.name, turn.right <= screen.width && turn.bottom <= screen.height * 0.4f)
            }
            assertTrue(screen.name, near.height > far.height && near.width >= far.width)
        }
    }

    @Test
    fun `on a screen with room the banner takes at most two thirds and leaves the route in sight`() {
        for (screen in listOf(tall, wide, small, short)) for (near in listOf(false, true)) {
            val turn = screen.over(near).turn
            assertTrue(screen.name, turn.width <= screen.width * 2f / 3f)
            val vehicleX = if (screen.upright) screen.width / 2f else screen.width * 0.6f
            assertNull(screen.name, MapHomeLayout.clearBelow(screen.over(near), screen.cards, 1f, vehicleX))
        }
        assertTrue(tall.over(false).turn.width <= tall.width / 2f)
    }

    @Test
    fun `a narrow pane moves the camera below the banner`() {
        val over = pane.over(true)
        val top = MapHomeLayout.clearBelow(over, pane.cards, 1f, pane.width / 2f)
        assertNotNull(top)
        val road = MapHomeLayout.roadHeight(MapHomeLayout.ROAD_ROWS, over.turn.height)
        assertTrue(top!! >= over.turn.bottom + road + MapHomeLayout.thenHeight(MapHomeLayout.THEN_ROWS, pane.cards, 1f))
        assertTrue("room left for the map", top < pane.height / 2f)
    }

    @Test
    fun `the trip and speed cards fit under the large banner`() {
        for (screen in screens) {
            val over = screen.over(true)
            // A second row of road, the then line, then the trip card (about 60) with a little air.
            val under = MapHomeLayout.roadHeight(1, over.turn.height) + MapHomeLayout.thenHeight(MapHomeLayout.THEN_ROWS, screen.cards, 1f)
            assertTrue(screen.name, over.bottom - over.turn.bottom >= under + 60f * screen.cards)
            assertTrue(screen.name, over.low + over.tripWidth <= screen.width)
        }
    }

    @Test
    fun `the foot grows for a second row of the then line, and no further`() {
        assertEquals(38f, MapHomeLayout.thenHeight(1, 1f, 1f), 0f)
        assertEquals(60f, MapHomeLayout.thenHeight(2, 1f, 1f), 0f)
        assertEquals(60f, MapHomeLayout.thenHeight(3, 1f, 1f), 0f)
        assertEquals(120f, MapHomeLayout.thenHeight(2, 2f, 1f), 0f)
    }

    @Test
    fun `the banner grows by a row of the road name at a time, up to two`() {
        assertEquals(0f, MapHomeLayout.roadHeight(0, 100f), 0f)
        assertEquals(30.8f, MapHomeLayout.roadHeight(1, 100f), 0.001f)
        assertEquals(61.6f, MapHomeLayout.roadHeight(2, 100f), 0.001f)
        assertEquals(61.6f, MapHomeLayout.roadHeight(3, 100f), 0.001f)
    }

    @Test
    fun `small areas draw smaller cards, roomy ones do not`() {
        assertEquals(1f, MapHomeLayout.fit(600f, 960f), 0f)
        assertEquals(0.8f, MapHomeLayout.fit(320f, 600f), 0.001f)
        assertEquals(0.75f, MapHomeLayout.fit(600f, 260f), 0f)
    }
}
