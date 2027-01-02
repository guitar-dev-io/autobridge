package dev.autobridge.navigation.search

import dev.autobridge.navigation.route.GeoPoint
import dev.autobridge.navigation.route.HttpClient
import dev.autobridge.navigation.route.NominatimGeocoder
import dev.autobridge.navigation.route.PlaceSource
import dev.autobridge.navigation.route.PlaceSuggester
import java.io.IOException
import java.net.URLDecoder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The answers here are made up, in the shape Google's have (docs/SEARCH.md). */
@OptIn(ExperimentalCoroutinesApi::class)
class GooglePlacesTest {
    private val here = GeoPoint(13.77123, 100.63456)

    private fun array(size: Int, vararg at: Pair<Int, Any?>) = JSONArray().apply {
        repeat(size) { put(JSONObject.NULL) }
        at.forEach { (index, value) -> put(index, value ?: JSONObject.NULL) }
    }

    private fun list(vararg values: Any?) = JSONArray().apply { values.forEach { put(it ?: JSONObject.NULL) } }

    private fun answer(query: String, rows: JSONArray?) = ")]}'\n" + list(list(query, rows))

    private fun position(lat: Any?, lon: Any?) = if (lat == null && lon == null) null else list(null, null, lat, lon)

    private fun found(name: String?, lat: Any? = 14.0420288, lon: Any? = 100.7990952, address: String? = "ธัญบุรี 12110") =
        array(15, 14 to array(40, 11 to name, 9 to position(lat, lon), 39 to address))

    private fun offered(name: String, lat: Any? = 13.77, lon: Any? = 100.62, address: String? = "ลาดพร้าว 130") =
        array(23, 22 to array(14, 1 to list(name), 2 to list(address), 11 to position(lat, lon)))

    /** A header row comes before the places. */
    private fun searched(vararg places: JSONArray) = answer("q", list(array(15), *places))

    private class Server(var status: Int = 200, var body: String = "", var failure: IOException? = null, var wait: Long = 0) : HttpClient {
        val asked = mutableListOf<String>()
        override suspend fun send(url: String, body: String?): Pair<Int, String> {
            asked += url
            delay(wait)
            failure?.let { throw it }
            return status to this.body
        }
    }

    private var now = 0L
    private fun google(server: HttpClient) = GooglePlaces(server, { "th" }, { now })

    @Test fun readsASearchInGooglesOrder() = runTest {
        val server = Server(body = searched(found("9th Canale ไนน์ คาแนล"), found("หมู่บ้าน, 9th canale", address = null)))
        val found = google(server).search("ไนน์ คาแนล", here)!!
        assertEquals(listOf("9th Canale ไนน์ คาแนล, ธัญบุรี 12110", "หมู่บ้าน 9th canale"), found.map { it.place.label })
        assertEquals(GeoPoint(14.0420288, 100.7990952), found[0].place.point)
        assertEquals(PlaceSource.GOOGLE, found[0].source)
        // The position goes to about a kilometre.
        val url = URLDecoder.decode(server.asked.single(), "UTF-8")
        assertTrue(url, "!2d100.63!3d13.77!" in url && url.endsWith("&q=ไนน์ คาแนล") && "13.771" !in url)
    }

    @Test fun readsSuggestionsAndLeavesOutRowsWithoutAPosition() = runTest {
        val server = Server(body = answer("ซิตี้วิล", list(offered("ซิตี้วิลล่า ตึก E2"), offered("ดูสาขา", null, null), offered("ซิตี้วิลล่า", 13.78, 100.61))))
        val found = google(server).suggest("ซิตี้วิล", here)!!
        assertEquals(listOf("ซิตี้วิลล่า ตึก E2", "ซิตี้วิลล่า"), found.map { it.name })
        assertTrue("suggest=p" in server.asked.single())
    }

    @Test fun findingNothingIsAnAnswer() = runTest {
        val server = Server(body = searched())
        val google = google(server)
        assertEquals(emptyList<Any>(), google.search("qzx", here))
        server.body = answer("qzx", null)
        assertEquals(emptyList<Any>(), google.suggest("qzx", here))
        // Neither made Google be left alone.
        server.body = searched(found("A"))
        assertEquals(1, google.search("a", here)!!.size)
    }

    @Test fun anAnswerThatDoesNotReadAsExpectedIsNoneAndGoogleIsLeftAlone() = runTest {
        val wrong = listOf(
            "<html>Our systems have detected unusual traffic</html>",
            ")]}'\n{\"error\":1}",
            ")]}'\n[[\"q\",",
            ")]}'\n[[1,2]]",
            searched(found(null)),
            searched(found("A", lat = 100.7, lon = 14.0)),
            searched(found("A", lat = "14.0", lon = "100.7")),
            // A place with no position anywhere: the positions have moved.
            searched(found("A", null, null))
        )
        wrong.forEach { body ->
            val server = Server(body = body)
            val google = google(server)
            assertNull(body, google.search("a", here))
            assertNull(google.search("b", here))
            assertEquals(body, 1, server.asked.size)
        }
    }

    @Test fun aRefusalIsRespectedForHalfAnHourAndAFailureForAMinute() = runTest {
        listOf(429 to 30L, 403 to 30L, 503 to 30L, 500 to 1L).forEach { (status, minutes) ->
            now = 0
            val server = Server(status = status)
            val google = google(server)
            assertNull(google.search("a", here))
            now = minutes * 60_000 - 1
            assertNull(google.suggest("a", here))
            assertEquals("$status", 1, server.asked.size)
            now = minutes * 60_000
            server.status = 200
            server.body = searched(found("A"))
            assertEquals("$status", 1, google.search("a", here)!!.size)
        }
    }

    @Test fun noNetworkOrASlowAnswerIsGivenUp() = runTest {
        assertNull(google(Server(failure = IOException("down"))).search("a", here))
        assertNull(google(Server(wait = 60_000)).search("a", here))
        assertEquals(6_000L, currentTime)
    }

    @Test fun aQuestionAskedAgainIsNotSentAgain() = runTest {
        val server = Server(body = searched(found("A")))
        val google = google(server)
        google.search("a", here)
        google.search("a", here)
        assertEquals(1, server.asked.size)
    }

    // ----- In the one search -----

    private class Servers(val google: Server) : HttpClient {
        val asked = mutableListOf<String>()
        override suspend fun send(url: String, body: String?): Pair<Int, String> {
            asked += url
            return when {
                "google.com" in url -> google.send(url, body)
                "photon" in url -> 200 to """{"features":[{"geometry":{"coordinates":[100.54,13.74]},"properties":{"name":"สยามโฟตอน","osm_type":"N","osm_id":2}}]}"""
                else -> 200 to """[{"lat":"13.7466","lon":"100.539","osm_type":"way","osm_id":1,"display_name":"สยามโอเอสเอ็ม"}]"""
            }
        }
        val toGoogle get() = asked.count { "google.com" in it }
    }

    private object NoMap : OfflinePlaces {
        override val ready = false
        override suspend fun search(query: String, here: GeoPoint?, limit: Int) = emptyList<dev.autobridge.navigation.route.Suggestion>()
        override suspend fun nearby(kind: String, here: GeoPoint, limit: Int) = emptyList<dev.autobridge.navigation.route.Suggestion>()
    }

    private fun engine(servers: Servers, on: () -> Boolean): PlaceSearch {
        val geocoder = NominatimGeocoder("https://geo.test", servers, "th")
        val google = google(servers)
        return PlaceSearch({ geocoder }, PlaceSuggester(servers, "https://photon.test/api/"), NoMap, { true }, google = { google.takeIf { on() } })
    }

    @Test fun switchedOnGooglesListIsShownAsItIs() = runTest {
        // Two at one spot, and the one named like the words last: neither merged nor ranked.
        val servers = Servers(Server(body = searched(found("ตึก E1"), found("ตึก E1"), found("สยาม"))))
        val engine = engine(servers) { true }
        assertEquals(listOf("ตึก E1", "ตึก E1", "สยาม"), engine.search("สยาม", here).places.map { it.name })
        // A word for a kind of place goes to Google as typed too.
        engine.search("ปั๊มน้ำมันใกล้ฉัน", here)
        servers.google.body = answer("สยาม", list(offered("Z"), offered("A")))
        assertEquals(listOf("Z", "A"), engine.suggest("สยาม", here, network = true)!!.map { it.name })
        assertEquals(3, servers.asked.size)
        assertEquals(3, servers.toGoogle)
    }

    @Test fun theOthersAnswerWhenGoogleDoesNot() = runTest {
        val servers = Servers(Server(status = 429))
        val engine = engine(servers) { true }
        assertEquals(PlaceSource.OSM, engine.search("สยาม", here).places.first().source)
        assertTrue(engine.suggest("สยาม", here, network = true)!!.isNotEmpty())
        // Refused once, not asked again.
        assertEquals(1, servers.toGoogle)
    }

    @Test fun theOthersAnswerWhenGoogleFindsNothing() = runTest {
        val servers = Servers(Server(body = searched()))
        assertTrue(engine(servers) { true }.search("สยาม", here).places.isNotEmpty())
    }

    @Test fun switchedOffNothingGoesToGoogle() = runTest {
        val servers = Servers(Server(body = searched(found("A"))))
        val engine = engine(servers) { false }
        assertTrue(engine.search("สยาม", here).places.none { it.source == PlaceSource.GOOGLE })
        engine.suggest("สยาม", here, network = true)
        assertEquals(0, servers.toGoogle)
    }

    @Test fun withSuggestionsOffTypedWordsStayOnThePhone() = runTest {
        val servers = Servers(Server(body = searched(found("A"))))
        engine(servers) { true }.suggest("สยาม", here, network = false)
        assertEquals(emptyList<String>(), servers.asked)
    }
}
