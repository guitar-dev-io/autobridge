package dev.autobridge.navigation.route

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaceSuggesterTest {
    private fun feature(name: String?, lat: Double, lon: Double, kind: String, more: String = "") =
        """{"geometry":{"coordinates":[$lon,$lat]},"properties":{${name?.let { "\"name\":\"$it\"," }.orEmpty()}"osm_value":"$kind"$more}}"""

    private fun body(vararg features: String) = """{"features":[${features.joinToString(",")}]}"""

    @Test
    fun oneRowForAStationAndItsPlatforms() {
        val answer = body(
            feature("สยาม", 13.7456, 100.5341, "station", ""","street":"ถนนพระรามที่ 1","district":"ปทุมวัน","city":"กรุงเทพมหานคร","state":"กรุงเทพมหานคร""""),
            feature("สยาม", 13.7457, 100.5343, "stop"),
            feature("สยาม", 14.9, 102.1, "village"),
            feature(null, 13.7, 100.5, "massage", ""","street":"ถนนสีลม""""),
            feature(null, 13.7, 100.5, "massage")
        )
        val found = runBlocking { PlaceSuggester({ _, _ -> 200 to answer }).suggest("สยาม", null) }!!
        assertEquals(listOf("station", "village", "massage"), found.map { it.kind })
        assertEquals("สยาม, ถนนพระรามที่ 1, ปทุมวัน, กรุงเทพมหานคร", found[0].place.label)
        assertEquals("ถนนสีลม", found[2].place.label)
    }

    @Test
    fun sendsARoughPlaceAndEachQuestionOnce() {
        val urls = mutableListOf<String>()
        val suggester = PlaceSuggester({ url, _ -> urls += url; 200 to body() })
        runBlocking {
            assertEquals(emptyList<Suggestion>(), suggester.suggest("ส", BANGKOK))
            suggester.suggest("สย", BANGKOK)
            suggester.suggest("สย ", BANGKOK)
        }
        val url = urls.single()
        assertTrue(url, url.contains("lat=13.8&lon=100.6") && !url.contains("13.75"))
    }

    @Test
    fun noAnswerIsNotNothingFound() = runBlocking {
        assertNull(PlaceSuggester({ _, _ -> throw IOException("offline") }).suggest("siam", null))
        assertNull(PlaceSuggester({ _, _ -> 429 to "" }).suggest("siam", null))
        assertNull(PlaceSuggester({ _, _ -> 200 to "<html>" }).suggest("siam", null))
    }

    @Test
    fun ownPlacesThatStartWithTheWordsComeFirst() {
        val a = Destination(BANGKOK, "Big Siam, Road")
        val b = Destination(BANGKOK, "Siam Paragon")
        assertEquals(listOf(b, a), PlaceSuggester.matching(listOf(a, Destination(BANGKOK, "Home"), b), "siam"))
    }

    private companion object {
        val BANGKOK = GeoPoint(13.7563, 100.5518)
    }
}
