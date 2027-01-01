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

    @Test fun aSharedPinKeepsItsName() {
        val short = "https://maps.app.goo.gl/22NNZry"
        val long = "https://www.google.com/maps/place/Si+Phraya+Noodle+House/@13.73,100.51,15z/data=!4m6!3m5!1s0x0:0x0!8m2!3d13.7303722!4d100.5172126!16s%2Fg%2F1?entry=tts"
        val place = runBlocking { SharedPlace.read(short) { if (it == short) long else null } }!!.place!!
        assertEquals("Si Phraya Noodle House", place.label)
        assertEquals(GeoPoint(13.7303722, 100.5172126), place.point)
    }

    private fun read(text: String, redirects: Map<String, String> = emptyMap()) =
        runBlocking { SharedPlace.read(text) { redirects[it] } }!!

    @Test fun aRouteEndingAtADroppedPointGoesThereNotToItsOrigin() {
        val route = "https://www.google.com/maps/dir/9th+Canale/13.7712292,100.6280048/data=!4m12!4m11!1m5!1m4!1s0x311d7800112e2f05:0x1eb3d55a341a76c2" +
            "!8m2!3d14.042028799999999!4d100.7990952!1m1!4e1!3e0"
        assertEquals("13.7712292,100.6280048", read(route).place!!.let { "${it.point.lat},${it.point.lon}" })
    }

    @Test fun aRouteEndingAtAPlaceGoesToItsPin() {
        // What https://maps.app.goo.gl/8BYeESARNPYCRzwm6 forwards to, without its tracking parameters.
        val short = "https://maps.app.goo.gl/8BYeESARNPYCRzwm6"
        val long = "https://www.google.com/maps/dir/13.7712292,100.6280048/9th+Canale+%E0%B9%84%E0%B8%99%E0%B8%99%E0%B9%8C+%E0%B8%84%E0%B8%B2%E0%B9%81%E0%B8%99%E0%B8%A5/" +
            "data=!4m12!4m11!1m1!4e1!1m5!1m4!1s0x311d7800112e2f05:0x1eb3d55a341a76c2!8m2!3d14.042028799999999!4d100.7990952!2m1!11b1!3e0?utm_source=mstt_0"
        val found = read(short, mapOf(short to long))
        assertEquals(GeoPoint(14.042028799999999, 100.7990952), found.place!!.point)
        assertEquals("9th Canale ไนน์ คาแนล", found.place!!.label)
        assertFalse(found.onlyForMaps)
    }

    @Test fun aGoogleLinkWithoutAPositionIsLeftToGoogleMaps() {
        val short = "https://maps.app.goo.gl/JaUozQZcrxFM3nj47"
        val found = read(short, mapOf(short to "https://maps.google.com?q=Tonkatsu+Maisen,+Aoyama,+Tokyo&ftid=0x60188ca1:0x1f&entry=gps"))
        assertTrue(found.onlyForMaps)
        assertNull(found.place)
        assertEquals("Tonkatsu Maisen, Aoyama, Tokyo", found.query)
        val named = read("https://www.google.com/maps/place/Wat+Pho,+Bangkok/data=!4m2!3m1!1s0x0:0x1")
        assertTrue(named.onlyForMaps)
        assertEquals("Wat Pho, Bangkok", named.query)
    }

    @Test fun otherSharesWithoutAPositionAreStillSearched() {
        listOf("Central World", "geo:0,0?q=Central+World", "Central World\nhttps://maps.app.goo.gl/x",
            "Central World\nhttps://maps.apple.com/?q=x").forEach { assertFalse(it, read(it).onlyForMaps) }
        assertFalse(read("https://www.google.com/maps?q=13.7,100.5").onlyForMaps)
    }

    @Test fun mapLinksAreToldFromOtherLinks() {
        listOf("Wat Pho\nhttps://maps.app.goo.gl/abc", "https://www.google.co.th/maps/place/X", "https://maps.google.com/?q=1,2",
            "https://maps.apple.com/?ll=13.7,100.5", "geo:13.7,100.5").forEach { assertTrue(it, SharedPlace.isMapLink(it)) }
        listOf("https://youtu.be/abc", "https://www.google.com/search?q=maps", "https://www.google.com/mapsearch", "https://goo.gl/x", "Siam",
            "https://www.openstreetmap.org/about").forEach { assertFalse(it, SharedPlace.isMapLink(it)) }
    }
}
