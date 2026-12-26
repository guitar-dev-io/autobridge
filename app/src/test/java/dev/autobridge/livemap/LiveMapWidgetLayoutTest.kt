package dev.autobridge.livemap

import dev.autobridge.car.HomeDashboardContent
import dev.autobridge.car.HomeDashboardLayout
import dev.autobridge.car.MenuBox
import dev.autobridge.livemap.LiveMapFeature.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveMapWidgetLayoutTest {
    private val wide = MenuBox(0f, 0f, 1280f, 720f)
    private val tall = MenuBox(0f, 40f, 720f, 1280f)
    private val small = MenuBox(0f, 0f, 800f, 400f)

    @Test fun `the map sits beside the home on a wide screen and above it on a tall one`() {
        val across = LiveMapWidgetLayout.split(wide, Size.COMPACT, 1f)
        assertEquals(wide.top, across.map.top)
        assertEquals(wide.bottom, across.home!!.bottom)
        assertTrue(across.map.right < across.home!!.left)
        val down = LiveMapWidgetLayout.split(tall, Size.COMPACT, 1f)
        assertEquals(tall.right, down.map.right)
        assertTrue(down.map.bottom < down.home!!.top)
        assertEquals(tall.top, down.map.top)
    }

    @Test fun `expanded is bigger than compact and fullscreen is everything`() {
        for (safe in listOf(wide, tall, small)) {
            val compact = LiveMapWidgetLayout.split(safe, Size.COMPACT, 1f).map
            val expanded = LiveMapWidgetLayout.split(safe, Size.EXPANDED, 1f).map
            assertTrue(expanded.width * expanded.height > compact.width * compact.height)
            val full = LiveMapWidgetLayout.split(safe, Size.FULLSCREEN, 1f)
            assertEquals(safe, full.map)
            assertNull(full.home)
        }
    }

    @Test fun `the home always lays out in what is left`() {
        for (safe in listOf(wide, tall, small)) for (size in listOf(Size.COMPACT, Size.EXPANDED)) {
            val home = LiveMapWidgetLayout.split(safe, size, 1f).home!!
            val layout = HomeDashboardLayout.compute(home, 1f, List(8) { "Card" }, HomeDashboardContent(), { t, s -> t.length * s * 0.5f })
            assertTrue(layout.cards.isNotEmpty())
            layout.cards.forEach { assertTrue("$safe $size $it in $home", it.left >= home.left && it.right <= home.right) }
        }
    }

    @Test fun `controls are inside the map, apart, and big enough to hit`() {
        for (state in LiveMapState.entries) for (size in listOf(Size.COMPACT, Size.EXPANDED, Size.FULLSCREEN, null)) {
            for (density in listOf(1f, 1.5f)) {
                val map = LiveMapWidgetLayout.split(small, size ?: Size.COMPACT, density).map
                val buttons = LiveMapWidgetLayout.buttons(map, state, size, density)
                buttons.forEach {
                    assertTrue(it.box.left >= map.left && it.box.right <= map.right && it.box.bottom <= map.bottom)
                    assertTrue(it.box.width >= LiveMapWidgetLayout.BUTTON_DP * density - 0.01f)
                }
                buttons.zipWithNext().forEach { (a, b) -> assertTrue(b.box.right < a.box.left) }
            }
        }
    }

    @Test fun `fullscreen always has its way out`() = LiveMapState.entries.forEach { state ->
        assertNotNull(
            LiveMapWidgetLayout.buttons(small, state, Size.FULLSCREEN, 1.5f).firstOrNull { it.action == LiveMapAction.EXIT_FULLSCREEN }
        )
    }
}
