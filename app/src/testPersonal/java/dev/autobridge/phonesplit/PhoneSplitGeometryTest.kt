package dev.autobridge.phonesplit

import dev.autobridge.phonesplit.PhoneSplitPane.PHONE_APP
import dev.autobridge.phonesplit.PhoneSplitPane.WEB
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneSplitGeometryTest {
    private fun rects(layout: PhoneSplitLayout, swapped: Boolean = false, w: Int = 1288, h: Int = 720) =
        PhoneSplitGeometry.rects(layout, swapped, w, h)

    @Test
    fun `ratios are shared out of what the seam leaves`() {
        mapOf(
            PhoneSplitLayout.HALF to 640, PhoneSplitLayout.WIDE_FIRST to 896, PhoneSplitLayout.WIDE_SECOND to 384
        ).forEach { (layout, first) ->
            val panes = rects(layout)
            assertEquals(first.toFloat(), panes.getValue(PHONE_APP).width.toFloat(), 1f)
            assertEquals(panes.getValue(PHONE_APP).right + PhoneSplitGeometry.SEAM_PX, panes.getValue(WEB).left)
            assertEquals(1288, panes.getValue(WEB).right)
            assertTrue(panes.values.all { it.top == 0 && it.height == 720 })
        }
    }

    @Test
    fun `swapping changes the sides, not the ratio`() {
        val normal = rects(PhoneSplitLayout.WIDE_FIRST)
        val swapped = rects(PhoneSplitLayout.WIDE_FIRST, swapped = true)
        assertEquals(normal.getValue(PHONE_APP), swapped.getValue(WEB))
        assertEquals(normal.getValue(WEB), swapped.getValue(PHONE_APP))
    }

    @Test
    fun `a portrait surface is split top and bottom`() {
        val panes = rects(PhoneSplitLayout.HALF, w = 720, h = 1288)
        assertEquals(720, panes.getValue(WEB).width)
        assertEquals(panes.getValue(PHONE_APP).bottom + PhoneSplitGeometry.SEAM_PX, panes.getValue(WEB).top)
    }

    @Test
    fun `a full screen layout shows one pane over everything`() {
        assertEquals(setOf(PHONE_APP), rects(PhoneSplitLayout.APP_ONLY).keys)
        assertEquals(setOf(WEB), rects(PhoneSplitLayout.WEB_ONLY, swapped = true).keys)
        assertEquals(1288, rects(PhoneSplitLayout.WEB_ONLY).getValue(WEB).width)
    }

    @Test
    fun `no surface means no panes`() = assertTrue(rects(PhoneSplitLayout.HALF, w = 0).isEmpty())

    @Test
    fun `a touch belongs to one pane, in its own coordinates`() {
        val panes = rects(PhoneSplitLayout.HALF)
        assertEquals(PhoneSplitGeometry.Hit(PHONE_APP, 10f, 20f), PhoneSplitGeometry.hit(panes, 10f, 20f))
        val left = panes.getValue(WEB).left
        assertEquals(PhoneSplitGeometry.Hit(WEB, 5f, 20f), PhoneSplitGeometry.hit(panes, left + 5f, 20f))
        assertNull("the seam", PhoneSplitGeometry.hit(panes, left - 2f, 20f))
        assertNull("outside", PhoneSplitGeometry.hit(panes, -0.5f, 20f))
    }

    @Test
    fun `the layout button reaches every layout and comes round`() {
        val seen = generateSequence(PhoneSplitLayout.HALF) { it.next() }.take(PhoneSplitLayout.entries.size).toSet()
        assertEquals(PhoneSplitLayout.entries.toSet(), seen)
        assertEquals(PhoneSplitLayout.HALF, PhoneSplitLayout.WEB_ONLY.next())
    }
}
