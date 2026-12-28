package dev.autobridge.navigation.route

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SharedPlaceTest {
    private fun find(text: String, redirects: Map<String, String> = emptyMap()) = runBlocking {
        SharedPlace.find(text) { asked.add(it); redirects[it] }
    }

    private val asked = mutableListOf<String>()

    @Test fun aShortLinkIsFollowedToItsPin() {
        val short = "https://maps.app.goo.gl/abc123"
        val long = "https://www.google.com/maps/place/Wat+Pho/@13.70,100.40,17z/data=!3m1!4b1!4m6!3m5!1s0x0:0x0!8m2!3d13.7465!4d100.4927"
        // The pin, not the middle of the screen behind the "@".
        assertEquals("13.7465,100.4927", find("Wat Pho\n$short", mapOf(short to long)))
        assertEquals(listOf(short), asked)
    }

    @Test fun onlyMapShortenersAreAsked() {
        find("https://example.com/x")
        find("https://goo.gl/other")
        find("https://maps.app.goo.gl.example.com/x")
        assertTrue(asked.isEmpty())
        assertTrue(SharedPlace.isShort("https://goo.gl/maps/x"))
    }

    @Test fun aLoopOfRedirectsEnds() {
        val short = "https://maps.app.goo.gl/loop"
        assertEquals("Somewhere", find("Somewhere $short".replace(" ", "\n"), mapOf(short to short)))
        assertEquals(4, asked.size)
    }

    @Test fun withoutAnAnswerTheSharedWordsAreSearched() =
        assertEquals("Central World, Bangkok", find("Central World, Bangkok\nhttps://maps.app.goo.gl/x"))

    @Test fun otherMapsLinksCarryTheirOwnPosition() {
        assertEquals("13.7,100.5", find("https://maps.apple.com/?ll=13.7,100.5&q=Home"))
        assertEquals("13.7,100.5", find("https://www.openstreetmap.org/?mlat=13.7&mlon=100.5#map=17/1/2"))
    }

    @Test fun plainWordsAndNothing() {
        assertEquals("Siam", find("  Siam "))
        assertNull(find("https://example.com/"))
        assertNull(find(""))
    }
}
