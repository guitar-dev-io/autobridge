package dev.autobridge.car

import dev.autobridge.bridge.BridgeSource
import dev.autobridge.bridge.BridgeStore
import dev.autobridge.bridge.EngineKind
import dev.autobridge.navigation.route.MapPanelFeed
import dev.autobridge.navigation.route.MapScene
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The map home: the map's share of the car's screen and the column beside it. */
class MapHomeLayoutTest {
    private val eight = List(8) { "Card $it" }

    private fun content(playing: Boolean): HomeDashboardContent {
        val source = BridgeSource("https://m.youtube.com/watch?v=x", "Song")
        return HomeDashboardContent(
            continueWatching = if (!playing) null else ContinueItem(
                source = source,
                snapshot = BridgeStore.Snapshot(source, EngineKind.BROWSER, 1L, 1L, 2L),
                title = "Song", sourceLabel = "YouTube", artwork = Artwork(HomeMenuGlyph.GLOBE, 0x112233, null),
                positionMs = 1L, durationMs = 2L
            )
        )
    }

    private fun column(box: MenuBox, density: Float = 1f, playing: Boolean = true, labels: List<String> = eight, textScale: Float = 1f, vehicle: Boolean = false) =
        HomeDashboardLayout.compute(
            box, density, labels, content(playing), { text, size -> text.length * size * 0.5f },
            look = HomeDashboardLook.DEFAULT.besideMap().copy(textScale = textScale), showVehicle = vehicle, besideMap = true
        )

    /** Surfaces of real units and the DHU's profiles, as the host leaves them. */
    private val surfaces = listOf(
        MenuBox(0f, 0f, 776f, 300f) to 1f,
        MenuBox(0f, 0f, 800f, 400f) to 1f,
        MenuBox(0f, 0f, 1184f, 720f) to 1f,
        MenuBox(96f, 0f, 1280f, 640f) to 1f,
        MenuBox(0f, 0f, 1920f, 1000f) to 1.5f,
        MenuBox(0f, 0f, 1920f, 720f) to 1f,
        MenuBox(0f, 0f, 1080f, 1700f) to 1.5f
    )

    @Test
    fun `the map takes three fifths on the left and the column the rest`() {
        val layout = MapHomeLayout.of(MenuBox(0f, 0f, 1200f, 700f), 1f)!!
        assertEquals(720f, layout.picture.right)
        assertEquals(MenuBox(720f, 0f, 1200f, 700f), layout.home)
    }

    @Test
    fun `the map and the column start and end level, with the header beside the host's buttons`() {
        val surface = MenuBox(0f, 0f, 1280f, 720f)
        val safe = MenuBox(8f, 90f, 1184f, 712f)
        val layout = MapHomeLayout.of(safe, 1f, surface)!!
        val column = HomeDashboardLayout.compute(
            layout.home, 1f, eight, content(true), { text, size -> text.length * size * 0.5f },
            look = HomeDashboardLook.DEFAULT.besideMap(), besideMap = true, surfaceTop = 0f
        )
        assertEquals(12f, layout.picture.top)
        assertEquals(layout.picture.bottom, column.moreCard!!.bottom)
        assertTrue(column.header && column.logo.bottom <= 90f)
        assertEquals("the card has the band's height back", 90f, column.hero!!.card.top)
        assertTrue(layout.overlay(1f, 1f).turn.top >= 90f)
    }

    @Test
    fun `a tall screen has the map above`() {
        val layout = MapHomeLayout.of(MenuBox(0f, 0f, 800f, 1280f), 1f)!!
        assertEquals(layout.map.bottom, layout.home.top)
        assertTrue(layout.map.height > layout.home.height)
    }

    @Test
    fun `a screen with no room for both keeps the ordinary home`() {
        assertNull(MapHomeLayout.of(MenuBox(0f, 0f, 560f, 300f), 1f))
        assertNull(MapHomeLayout.of(MenuBox(0f, 0f, 1200f, 200f), 1f))
        assertNull(MapHomeLayout.of(MenuBox(0f, 0f, 400f, 420f), 1f))
    }

    @Test
    fun `nothing in the column overlaps or leaves it, whatever the screen and text size`() {
        for ((surface, density) in surfaces) for (playing in listOf(true, false)) for (textScale in listOf(1f, 1.3f)) for (vehicle in listOf(true, false)) {
            val name = "$surface playing=$playing text=$textScale vehicle=$vehicle"
            val side = MapHomeLayout.of(surface, density)!!.home
            val layout = column(side, density, playing, textScale = textScale, vehicle = vehicle)
            val card = layout.hero?.card ?: layout.emptyHero ?: layout.strip?.card ?: layout.emptyStrip
            assertNotNull(name, card)
            val boxes = layout.cards + listOfNotNull(card, layout.moreCard, layout.vehicleStrip, layout.logo.takeIf { layout.header })
            boxes.forEach {
                assertTrue("$name $it", it.left >= side.left && it.right <= side.right + 0.5f && it.top >= side.top && it.bottom <= side.bottom + 0.5f)
            }
            for (i in boxes.indices) for (j in i + 1 until boxes.size) {
                val (a, b) = boxes[i] to boxes[j]
                assertTrue("$name $a $b", a.right <= b.left + 0.5f || b.right <= a.left + 0.5f || a.bottom <= b.top + 0.5f || b.bottom <= a.top + 0.5f)
            }
            layout.hero?.let {
                assertTrue("$name title over the progress", it.text.bottom <= it.progress.top + 0.5f && it.art.bottom <= it.progress.top + 0.5f)
                assertTrue("$name times over the controls", it.times.bottom <= it.play.top + 0.5f)
                assertTrue("$name controls", it.previous.right <= it.play.left && it.play.right <= it.next.left)
            }
            (layout.cards + listOfNotNull(layout.moreCard)).forEach {
                assertTrue("$name touch size", it.width >= 60f * density - 0.5f && it.height >= 60f * density - 0.5f)
            }
            assertEquals(name, 0f, layout.maxScroll, 0f)
        }
    }

    @Test
    fun `a usual screen shows the artwork large with the title under it`() {
        val hero = column(MapHomeLayout.of(MenuBox(0f, 0f, 1184f, 640f), 1f)!!.home).hero!!
        assertTrue(hero.art.bottom <= hero.text.top)
        assertTrue(hero.art.width > 300f)
    }

    @Test
    fun `cards that do not fit the row are behind its last tile`() {
        val layout = column(MenuBox(0f, 0f, 470f, 640f))
        assertTrue(layout.cards.size < eight.size)
        val more = layout.moreCard!!
        assertEquals(HomeRegion.MENU_MORE, layout.hit(more.centerX, more.centerY, 0f)?.region)
        assertEquals(HomeHit(HomeRegion.QUICK_ACCESS, 0), layout.hit(layout.cards[0].centerX, layout.cards[0].centerY, 0f))
        assertNull(column(MenuBox(0f, 0f, 470f, 640f), labels = eight.take(3)).moreCard)
    }

    @Test
    fun `the cards over the map stay inside it and apart`() {
        for ((surface, density) in surfaces) for (scale in listOf(0.9f, 1.3f)) {
            val layout = MapHomeLayout.of(surface, density)!!
            val over = layout.overlay(density, scale)
            assertTrue(over.turn.left >= layout.map.left && over.turn.right <= layout.map.right)
            assertTrue("room for the trip card under the turn", over.bottom - over.turn.bottom > 80f * density)
            for (button in listOf(over.tilt, over.whole)) {
                assertTrue(button.width >= 60f * density && button.height >= 60f * density)
                assertTrue(button.right <= layout.map.right && button.bottom < layout.map.bottom)
                assertTrue("buttons clear of the turn card", button.left >= over.turn.right || button.top >= over.turn.bottom)
            }
            assertTrue(over.tilt.bottom < over.whole.top)
        }
    }

    @Test
    fun `the vehicle keeps clear of the turn card and low in the map while guiding`() {
        for ((surface, density) in surfaces) {
            val layout = MapHomeLayout.of(surface, density)!!
            val still = MapHomeLayout.pictureSize(layout.picture, false)
            assertEquals(layout.picture.width.toInt() to layout.picture.height.toInt(), still)
            val (width, height) = MapHomeLayout.pictureSize(layout.picture, true)
            // The vehicle is in the middle of the picture, which is drawn from its top left corner.
            assertTrue(height / 2f > layout.overlay(density, 1f).turn.bottom - layout.picture.top)
            assertTrue(width / 2f in layout.picture.width * 0.55f..layout.picture.width * 0.7f)
        }
    }

    @Test
    fun `the large map widens with speed unless told not to`() {
        fun at(speed: Float, auto: Boolean = true) = MapPanelFeed.zoomFor(MapScene.DRIVING, speed, 2_000.0, auto)
        assertEquals(16.0, at(5f), 0.0)
        assertTrue(at(15f) in 15.0..15.5)
        assertEquals(14.25, at(30f), 0.0)
        assertEquals(16.0, at(30f, auto = false), 0.0)
        assertEquals(17.0, MapPanelFeed.zoomFor(MapScene.JUNCTION, 10f, 60.0, true), 0.0)
    }

    @Test
    fun `icons are named only when every name is whole`() {
        val box = MapHomeLayout.of(MenuBox(0f, 0f, 1184f, 640f), 1f)!!.home
        val named = column(box, labels = List(8) { "TV" })
        val plain = column(box, labels = List(8) { "A very long name for a card" })
        assertTrue(named.besideLabels)
        assertTrue(!plain.besideLabels)
        assertTrue("the icon makes room for its name", named.chipSize < plain.chipSize)
    }
}
