package dev.autobridge.navigation.search

import dev.autobridge.navigation.route.Destination
import dev.autobridge.navigation.route.GeoPoint
import dev.autobridge.navigation.route.HttpClient
import dev.autobridge.navigation.route.NominatimGeocoder
import dev.autobridge.navigation.route.PlaceSource
import dev.autobridge.navigation.route.PlaceSuggester
import dev.autobridge.navigation.route.RoutingError
import dev.autobridge.navigation.route.RoutingException
import dev.autobridge.navigation.route.Suggestion
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaceSearchTest {
    private val siam = GeoPoint(13.7463, 100.5347)

    private fun place(name: String, lat: Double = 13.7466, lon: Double = 100.5390, kind: String? = "mall", id: String? = null, source: PlaceSource = PlaceSource.OSM) =
        Suggestion(Destination(GeoPoint(lat, lon), name), kind, source, id)

    private class Downloaded(override val ready: Boolean = true, val named: List<Suggestion> = emptyList(), val near: List<Suggestion> = emptyList()) : OfflinePlaces {
        override suspend fun search(query: String, here: GeoPoint?, limit: Int) = named
        override suspend fun nearby(kind: String, here: GeoPoint, limit: Int) = near
    }

    private fun nominatim(name: String, id: Int, type: String = "mall") =
        """[{"lat":"13.7466","lon":"100.5390","type":"$type","osm_type":"way","osm_id":$id,"name":"$name","display_name":"$name, ถนนราชดำริ, กรุงเทพมหานคร"}]"""

    private fun photon(name: String, id: Int, type: String = "bus_stop") =
        """{"features":[{"geometry":{"coordinates":[100.5405,13.7473]},"properties":{"name":"$name","osm_type":"N","osm_id":$id,"osm_value":"$type"}}]}"""

    private fun engine(http: HttpClient, offline: OfflinePlaces = Downloaded(false), online: Boolean = true): PlaceSearch {
        val geocoder = NominatimGeocoder("https://geo.test", http, "th")
        return PlaceSearch({ geocoder }, PlaceSuggester(http, "https://photon.test/api/"), offline, { online })
    }

    // ----- Text -----

    @Test fun foldsWhatPeopleLeaveOut() {
        assertEquals(PlaceText.squeeze("เซ็นทรัล เวิลด์"), PlaceText.squeeze("เซนทรัลเวิลด"))
        assertEquals(PlaceText.squeeze("แม่กลอง"), PlaceText.squeeze("เเม่กลอง"))
        assertEquals(PlaceText.squeeze("น้ำตก"), PlaceText.squeeze("น้\u0E4D\u0E32ตก"))
        assertEquals("cafe amazon 7", PlaceText.fold("Café  Amazon-๗"))
        assertEquals("โรงพยาบาลศิริราช", PlaceText.expand("รพ.ศิริราช"))
        assertEquals("โรงพยาบาลศิริราช", PlaceText.expand("รพ. ศิริราช"))
        assertEquals("โรงเรียนสตรีวิทยา", PlaceText.expand("ร.ร.สตรีวิทยา"))
        assertEquals("รพีพรรณ", PlaceText.expand("รพีพรรณ"))
        assertEquals("ซีคอนสแควร์", PlaceText.expand("ซีคอนสแควร์"))
    }

    @Test fun knowsAKindFromAName() {
        assertEquals("fuel", PlaceKinds.of("ปั๊มน้ำมันใกล้ฉัน"))
        assertEquals("fuel", PlaceKinds.of("ปั้มน้ำมัน"))
        assertEquals("fuel", PlaceKinds.of("Gas station near me"))
        assertEquals("cafe", PlaceKinds.of("ร้านกาแฟ"))
        assertNull(PlaceKinds.of("ปั๊ม ปตท. วิภาวดี"))
        assertNull(PlaceKinds.of("โรงพยาบาลศิริราช"))
        assertNull(PlaceKinds.of("ใกล้ฉัน"))
    }

    // ----- Ranking and doubles -----

    @Test fun onePlaceFromThreeSourcesIsShownOnce() {
        val found = PlaceRank.merge("เซ็นทรัลเวิลด์", siam, listOf(
            listOf(place("เซ็นทรัลเวิลด์, ถนนราชดำริ, กรุงเทพ", id = "W1")),
            listOf(place("เซ็นทรัลเวิลด์", 13.7473, 100.5405, "bus_stop", "N2"), place("ดิ ออฟฟิศเศส แอท เซ็นทรัลเวิลด์", 13.7459, 100.5383, "commercial", "W3")),
            listOf(place("CentralWorld", id = "W1", source = PlaceSource.OFFLINE))), 10)
        assertEquals(listOf("W1", "W3"), found.map { it.osmId })
        // The mall and not its bus stop, with the full address.
        assertEquals("เซ็นทรัลเวิลด์, ถนนราชดำริ, กรุงเทพ", found[0].place.label)
        assertEquals("mall", found[0].kind)
    }

    @Test fun anotherNameOfAPlaceCountsAsItsName() {
        val mall = place("สยามพารากอน", 13.7468, 100.5350, id = "W1").copy(aka = listOf("สยามพารากอน", "siamparagon"))
        val shop = place("Kanori Siam Paragon", 13.7477, 100.5349, "restaurant", "N2")
        assertEquals("W1", PlaceRank.merge("Siam Paragon", siam, listOf(listOf(shop, mall)), 5).first().osmId)
    }

    @Test fun twoShopsOfAChainStayTwo() {
        val a = place("7-Eleven", 13.7460, 100.5340, "convenience", "N1")
        val b = place("7-Eleven", 13.7470, 100.5345, "convenience", "N2")
        assertFalse(PlaceRank.same(a, b))
        assertTrue(PlaceRank.same(a, place("7 eleven", 13.7461, 100.5340, "convenience", "N2")))
        // The building of one and the point inside it.
        assertTrue(PlaceRank.same(a, place("7-Eleven", 13.7465, 100.5341, "convenience", "W2")))
        assertFalse(PlaceRank.same(a, place("ปตท.", 13.7460, 100.5340, "fuel", "N3")))
    }

    @Test fun aCityByNameComesBeforeANearShopThatMentionsIt() {
        val city = place("เชียงใหม่", 18.79, 98.98, "city", "R1")
        val shop = place("เชียงใหม่ข้าวซอย", 13.7464, 100.5348, "restaurant", "N2")
        assertEquals(listOf("R1", "N2"), PlaceRank.merge("เชียงใหม่", siam, listOf(listOf(city, shop)), 5).map { it.osmId })
        assertEquals(listOf("R1", "N2"), PlaceRank.merge("เชียงใหม่", siam, listOf(listOf(shop, city)), 5).map { it.osmId })
    }

    @Test fun aStrayMatchAcrossTheWorldIsLeftOut() {
        val stray = place("Electro Magnetic Test", 37.39, -122.08)
        assertEquals(emptyList<Suggestion>(), PlaceRank.merge("zzqx google test", siam, listOf(listOf(stray)), 5))
        assertEquals(listOf(stray), PlaceRank.merge("electro magnetic", siam, listOf(listOf(stray)), 5))
        assertEquals(listOf(stray), PlaceRank.merge("zzqx google test", null, listOf(listOf(stray)), 5))
    }

    @Test fun ofEqualNamesTheNearerLeads() {
        val far = place("โลตัส", 18.79, 98.98, "supermarket", "W1")
        val near = place("โลตัส", 13.75, 100.54, "supermarket", "W2")
        assertEquals("W2", PlaceRank.merge("โลตัส", siam, listOf(listOf(far, near)), 5).first().osmId)
    }

    // ----- The engine -----

    @Test fun searchMergesServersAndMap() = runTest {
        val asked = ArrayList<String>()
        val found = engine({ url, _ ->
            synchronized(asked) { asked += url }
            200 to if ("photon" in url) photon("เซ็นทรัลเวิลด์", 2) else nominatim("เซ็นทรัลเวิลด์", 1)
        }, Downloaded(named = listOf(place("เซ็นทรัลเวิลด์", id = "W1", source = PlaceSource.OFFLINE), place("เซ็นทรัลเวิลด์ ลาดกระบัง", 13.72, 100.75, id = "W8", source = PlaceSource.OFFLINE),
            place("เซ็นทรัลเวิลด์ บางนา", 13.66, 100.64, id = "W9", source = PlaceSource.OFFLINE)))).search("เซ็นทรัลเวิลด์", siam)
        assertEquals("W1", found.places.first().osmId)
        assertEquals(3, found.places.size)
        assertFalse(found.offline)
        assertEquals(2, asked.size)
    }

    @Test fun withoutANetworkTheMapAnswersAndNothingIsSent() = runTest {
        val map = Downloaded(named = listOf(place("วัดอรุณ", source = PlaceSource.OFFLINE)), near = listOf(place("ปตท.", kind = "fuel", source = PlaceSource.OFFLINE)))
        val engine = engine({ _, _ -> error("no request expected") }, map, online = false)
        assertTrue(engine.search("วัดอรุณ", siam).offline)
        assertEquals("ปตท.", engine.search("ปั๊มน้ำมัน", siam).places.single().name)
        assertEquals("ปตท.", engine.nearby("fuel", siam).places.single().name)
        assertEquals("วัดอรุณ", engine.suggest("วัดอ", siam, network = true)!!.single().name)
        // Nothing of that name is an answer as well, once there is a map to ask.
        assertEquals(0, engine({ _, _ -> error("") }, Downloaded(), online = false).search("ไม่มี", siam).places.size)
    }

    @Test fun withNeitherNetworkNorMapItSaysSo() = runTest {
        val engine = engine({ _, _ -> throw IOException("no route to host") })
        listOf<suspend () -> Any>({ engine.search("วัดอรุณ", siam) }, { engine.nearby("fuel", siam) }).forEach { ask ->
            try {
                ask()
                fail()
            } catch (error: RoutingException) {
                assertEquals(RoutingError.NETWORK, error.error)
            }
        }
        assertNull(engine.suggest("วัด", siam, network = true))
    }

    @Test fun oneServerDownIsMadeUpForByTheOther() = runTest {
        val noNominatim = engine({ url, _ -> if ("photon" in url) 200 to photon("สยาม", 2, "station") else 500 to "" })
        assertEquals("สยาม", noNominatim.search("สยาม", siam).places.single().name)
        val noPhoton = engine({ url, _ -> if ("photon" in url) 500 to "" else 200 to nominatim("สยาม", 1) })
        assertEquals("สยาม", noPhoton.search("สยาม", siam).places.single().name)
    }

    @Test fun aSlowNetworkDoesNotHoldBackTheMap() = runTest {
        val engine = engine({ _, _ -> delay(15_000); throw IOException("timeout") }, Downloaded(named = listOf(place("วัดอรุณ", source = PlaceSource.OFFLINE))))
        val found = engine.search("วัดอรุณ", siam)
        assertTrue(found.offline)
        assertEquals(6_000L, currentTime)
        assertEquals(1, engine.suggest("วัดอ", siam, network = true)!!.size)
        assertEquals(7_500L, currentTime)
    }

    @Test fun aServerThatWasAskedTooOftenIsLeftAlone() = runTest {
        var nominatim = 0
        var photon = 0
        val engine = engine({ url, _ -> if ("photon" in url) photon++ else nominatim++; 429 to "" },
            Downloaded(named = listOf(place("วัดอรุณ", source = PlaceSource.OFFLINE))))
        repeat(3) { assertEquals(1, engine.search("วัดอรุณ", siam).places.size) }
        assertEquals(1, nominatim)
        assertEquals(1, photon)
    }

    @Test fun typingNeverAsksNominatimAndCanStayOnThePhone() = runTest {
        val asked = ArrayList<String>()
        val engine = engine({ url, _ -> asked += url; 200 to photon("สยาม", 2, "station") }, Downloaded(named = listOf(place("สยามพารากอน", source = PlaceSource.OFFLINE))))
        assertEquals(2, engine.suggest("สยาม", siam, network = true)!!.size)
        assertTrue(asked.single().startsWith("https://photon.test/"))
        assertEquals(1, engine.suggest("สยาม", siam, network = false)!!.size)
        assertEquals(1, asked.size)
    }

    @Test fun coordinatesNeedNoServer() = runTest {
        assertEquals(GeoPoint(13.7563, 100.5018), engine({ _, _ -> error("no request expected") }, online = false).search("13.7563, 100.5018", null).places.single().place.point)
    }

    // ----- Words that name nothing as they stand -----

    /** Answers by the words asked for: [known] from Nominatim, [loose] from Photon. */
    private fun byWords(known: Map<String, String>, loose: Map<String, String> = emptyMap()) = engine({ url, _ ->
        val words = java.net.URLDecoder.decode(Regex("[?&]q=([^&]*)").find(url)!!.groupValues[1], "UTF-8")
        200 to if ("photon" in url) """{"features":[${loose[words].orEmpty()}]}""" else "[${known[words].orEmpty()}]"
    })

    private fun row(name: String, lat: Double, lon: Double) = """{"lat":"$lat","lon":"$lon","display_name":"$name"}"""
    private fun feature(name: String, lat: Double, lon: Double, kind: String) =
        """{"geometry":{"coordinates":[$lon,$lat]},"properties":{"name":"$name","osm_value":"$kind"}}"""

    @Test fun aBrandAndAnAreaAreLookedUpInTurn() = runTest {
        val engine = byWords(
            mapOf("รัชโยธิน" to row("รัชโยธิน, จตุจักร", 13.829, 100.568)),
            mapOf("เมเจอร์" to listOf(feature("เมเจอร์ ปิ่นเกล้า", 13.777, 100.476, "cinema"), feature("เมเจอร์ ซีนีเพล็กซ์", 13.828, 100.569, "cinema")).joinToString(",")))
        assertEquals("เมเจอร์ ซีนีเพล็กซ์", engine.search("เมเจอร์ รัชโยธิน", siam).places.single().name)
        assertEquals("เมเจอร์ ซีนีเพล็กซ์", engine.search("เมเจอร์รัชโยธิน", siam).places.single().name)
    }

    @Test fun aBrandWrittenIntoTheAreaIsSetApart() = runTest {
        val engine = byWords(mapOf("โลตัส บางกรวยไทรน้อย" to row("เทสโก้ โลตัส บางบัวทอง, ถนนบางกรวย-ไทรน้อย, บางบัวทอง", 13.8976, 100.429)))
        assertEquals("เทสโก้ โลตัส บางบัวทอง", engine.search("โลตัสบางกรวยไทรน้อย", siam).places.first().name)
        assertEquals("ตลาด บางใหญ่", PlaceText.brandApart("ตลาดบางใหญ่"))
        assertEquals("โลตัส บางนา", PlaceText.brandApart("โลตัส บางนา"))
        assertEquals("สยาม", PlaceText.brandApart("สยาม"))
    }

    @Test fun aNameSharedWithItsAddressIsFoundByTheName() = runTest {
        val engine = byWords(mapOf("Wat Pho" to row("Wat Pho, Bangkok", 13.7465, 100.4927)))
        assertEquals("Wat Pho", engine.search("Wat Pho, 2 Sanam Chai Road Bangkok 10200", siam).places.single().name)
    }
}
