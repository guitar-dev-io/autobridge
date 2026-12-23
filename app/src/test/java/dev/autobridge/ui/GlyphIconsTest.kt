package dev.autobridge.ui

import dev.autobridge.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GlyphIconsTest {
    @Test
    fun `a symbol has an icon and ordinary text does not`() {
        assertEquals(R.drawable.ic_tile_settings, GlyphIcons.resFor("⚙"))
        assertNull(GlyphIcons.resFor("N"))
        assertNull(GlyphIcons.resFor(""))
        assertNull(GlyphIcons.resFor("ON"))
    }

    @Test
    fun `only the leading symbol of a label becomes an icon`() {
        assertEquals(1, GlyphIcons.iconLength("★ Favorites"))
        assertEquals(2, GlyphIcons.iconLength("❚❚"))
        assertEquals(3, GlyphIcons.iconLength("+10"))
        assertEquals(0, GlyphIcons.iconLength("Add ★"))
        assertEquals(0, GlyphIcons.iconLength("+100 km"))
        assertEquals(0, GlyphIcons.iconLength(""))
    }
}
