package dev.autobridge.car

import dev.autobridge.library.HomeSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HomeCardsTest {
    private val default = HomeCards.default

    @Test
    fun `nothing chosen is the home as designed`() {
        assertEquals(6, default.size)
        assertEquals(default, HomeCards.decode(null))
        assertEquals(default, HomeCards.decode(""))
    }

    @Test
    fun `a new section replaces the card and a shown one changes places`() {
        val mirror = HomeCards.placed(default, 1, HomeSection.MIRROR)
        assertEquals(HomeSection.MIRROR, mirror[1])
        assertFalse(HomeSection.TV in mirror)

        val swapped = HomeCards.placed(default, 0, default[5])
        assertEquals(default[5], swapped[0])
        assertEquals(default[0], swapped[5])
        assertEquals(default.toSet(), swapped.toSet())

        assertEquals(default, HomeCards.placed(default, 2, default[2]))
        assertEquals(default, HomeCards.placed(default, 9, HomeSection.MIRROR))
    }

    @Test
    fun `a choice survives being stored`() {
        val cards = HomeCards.placed(HomeCards.placed(default, 1, HomeSection.MIRROR), 0, HomeSection.WEATHER)
        assertEquals(cards, HomeCards.decode(cards.joinToString(",") { it.name }))
    }

    @Test
    fun `unknown and repeated names still give six different cards`() {
        for (stored in listOf("GONE,MIRROR,MIRROR", "RADIO", "REMOTE,,x", HomeCards.choices.joinToString(",") { it.name })) {
            val cards = HomeCards.decode(stored)
            assertEquals(stored, 6, cards.distinct().size)
            assertEquals(stored, 6, cards.size)
        }
        assertEquals(HomeSection.MIRROR, HomeCards.decode("GONE,MIRROR").first())
    }

    @Test
    fun `every choice has a card with its own icon`() {
        assertFalse(HomeSection.REMOTE in HomeCards.choices)
        HomeCards.choices.forEach { assertEquals(it.name, it.iconRes, HomeMenuItem.of(it).glyph.iconRes) }
    }

    @Test fun aChoiceSavedBeforeTheMapHasItWhereTheBrowserWas() {
        assertEquals(default, HomeCards.decode(HomeCards.migrate("STREAMING,TV,RADIO,WEB,YOUTUBE,YOUTUBE_MUSIC")))
        assertEquals(
            listOf(HomeSection.MIRROR, HomeSection.MAP),
            HomeCards.decode(HomeCards.migrate("MIRROR,WEB")).take(2)
        )
    }
}
