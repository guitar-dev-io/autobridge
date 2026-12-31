package dev.autobridge.navigation.route

import java.net.URLDecoder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaceSearchTest {
    private val here = GeoPoint(13.80, 100.55)
    private val asked = mutableListOf<String>()

    private fun row(name: String, lat: Double, lon: Double) = """{"lat":"$lat","lon":"$lon","display_name":"$name"}"""
    private fun feature(name: String, lat: Double, lon: Double, kind: String) =
        """{"geometry":{"coordinates":[$lon,$lat]},"properties":{"name":"$name","osm_value":"$kind"}}"""

    /** [known] and [loose] answer by the words asked for. */
    private fun search(known: Map<String, String>, loose: Map<String, String> = emptyMap(), status: Int = 200): PlaceSearch {
        fun words(url: String) = URLDecoder.decode(Regex("[?&]q=([^&]*)").find(url)!!.groupValues[1], "UTF-8")
        var now = 0L
        val geocoder = NominatimGeocoder("https://geo.test", { url, _ -> asked += words(url); status to "[${known[words(url)].orEmpty()}]" }, "th") { now += 2_000; now }
        return PlaceSearch(geocoder, PlaceSuggester({ url, _ -> 200 to """{"features":[${loose[words(url)].orEmpty()}]}""" }))
    }

    private fun PlaceSearch.names(query: String) = runBlocking { search(query, here) }.map { it.label.substringBefore(',') }

    @Test fun shortFormsAreSpelledOut() {
        assertEquals("โรงพยาบาลรามา", PlaceSearch.spelledOut("รพ.รามา"))
        assertEquals("โรงพยาบาลรามาธิบดี", PlaceSearch.spelledOut("รพ รามาธิบดี"))
        assertEquals("มหาวิทยาลัยเกษตร", PlaceSearch.spelledOut(" มหาลัยเกษตร "))
        assertEquals("ซอยลาดพร้าว 71", PlaceSearch.spelledOut("ซ.ลาดพร้าว  71"))
        assertEquals("ปตท วิภาวดี", PlaceSearch.spelledOut("ปตท วิภาวดี"))
    }

    @Test fun theOtherServerFillsInAndTheRightNameComesFirst() {
        val both = search(
            mapOf("เซ็นทรัลลาดพร้าว" to row("เซ็นทรัล ลาดพร้าว, ถนนพหลโยธิน", 13.816, 100.561)),
            mapOf("เซ็นทรัลลาดพร้าว" to listOf(
                feature("ชาชา - เซ็นทรัลลาดพร้าว", 13.8165, 100.5615, "restaurant"),
                feature("เซ็นทรัล ลาดพร้าว", 13.819, 100.563, "bus_stop"),
                feature("เซ็นทรัล ลาดพร้าว", 13.8161, 100.5611, "mall")).joinToString(","))
        )
        assertEquals(listOf("เซ็นทรัล ลาดพร้าว", "ชาชา - เซ็นทรัลลาดพร้าว"), both.names("เซ็นทรัลลาดพร้าว").distinct())
    }

    @Test fun chanceLikenessesAbroadAreLeftOut() {
        val found = search(mapOf("เจ๊ไฝ" to row("Rue du Cefi, Béziers", 43.3, 3.2)), mapOf("เจ๊ไฝ" to feature("เจ๊ไข่ ซีฟู้ด", 13.7, 100.5, "restaurant")))
        assertEquals(listOf("เจ๊ไข่ ซีฟู้ด"), found.names("เจ๊ไฝ"))
    }

    @Test fun aNamedPlaceAbroadIsStillFound() =
        assertEquals(listOf("Tokyo Tower"), search(mapOf("tokyo tower" to row("Tokyo Tower, Minato", 35.65, 139.74))).names("tokyo tower"))

    @Test fun aBrandAndAnAreaAreLookedUpInTurn() {
        val found = search(
            mapOf("รัชโยธิน" to row("รัชโยธิน, จตุจักร", 13.829, 100.568)),
            mapOf("เมเจอร์" to listOf(feature("เมเจอร์ ปิ่นเกล้า", 13.777, 100.476, "cinema"), feature("เมเจอร์ ซีนีเพล็กซ์", 13.828, 100.569, "cinema")).joinToString(","))
        )
        assertEquals("เมเจอร์ ซีนีเพล็กซ์", found.names("เมเจอร์ รัชโยธิน").first())
    }

    @Test fun aBrandWrittenIntoTheAreaIsSetApart() {
        val found = search(mapOf("โลตัส บางกรวยไทรน้อย" to listOf(
            row("ร้านอื่น, ตำบลอื่น", 13.81, 100.45),
            row("เทสโก้ โลตัส บางบัวทอง, ถนนบางกรวย-ไทรน้อย, บางบัวทอง", 13.8976, 100.429)).joinToString(",")))
        assertEquals(listOf("เทสโก้ โลตัส บางบัวทอง", "ร้านอื่น"), found.names("โลตัสบางกรวยไทรน้อย"))
        // The branch on that road was the answer: the area was not searched for as well.
        assertEquals("โลตัส บางกรวยไทรน้อย", asked.last())
        assertEquals("ตลาด บางใหญ่", PlaceSearch.brandApart("ตลาดบางใหญ่"))
        assertEquals("โลตัส บางนา", PlaceSearch.brandApart("โลตัส บางนา"))
        assertEquals("สยาม", PlaceSearch.brandApart("สยาม"))
    }

    @Test fun aNameSharedWithItsAddressIsFoundByTheName() {
        val found = search(mapOf("Wat Pho" to row("Wat Pho, Bangkok", 13.7465, 100.4927)))
        assertEquals(listOf("Wat Pho"), found.names("Wat Pho, 2 Sanam Chai Road Bangkok 10200"))
    }

    @Test fun oneServerDownIsNotAFailureBothAre() {
        assertEquals(listOf("Siam"), search(emptyMap(), mapOf("Siam" to feature("Siam", 13.74, 100.53, "station")), status = 500).names("Siam"))
        assertThrows(RoutingException::class.java) { search(emptyMap(), status = 500).names("Siam") }
        assertTrue(asked.isNotEmpty())
    }
}
