package dev.autobridge.navigation.route

import java.net.URLEncoder
import java.util.Locale
import org.json.JSONException
import org.json.JSONObject

/** Where a found place comes from. Google's only with the user's switch, see docs/SEARCH.md. */
enum class PlaceSource { OSM, OFFLINE, GOOGLE }

/**
 * A place offered to the user. [kind] is its OpenStreetMap value ("fuel", "station"), for a picture;
 * [osmId] ("W157482067") tells that two servers mean the same one. [aka] holds its other names, folded,
 * where they are known: a search by one of those is a match by name too.
 */
data class Suggestion(
    val place: Destination,
    val kind: String? = null,
    val source: PlaceSource = PlaceSource.OSM,
    val osmId: String? = null,
    val aka: List<String> = emptyList()
) {
    val name: String get() = place.label.substringBefore(", ")

    companion object {
        /** "way" or "W" and a number, as the servers write them. */
        fun osmId(type: String, id: Long): String? = type.firstOrNull()?.uppercaseChar()?.takeIf { it in "NWR" && id > 0 }?.let { "$it$id" }
    }
}

/**
 * Suggestions while typing, from Photon: a search over OpenStreetMap that is made for it, which
 * Nominatim's public server forbids. It learns the letters typed and the region the phone is in,
 * rounded to about ten kilometres so that near places come first. The caller waits for a pause in
 * the typing and cancels a question that is no longer wanted.
 */
class PlaceSuggester(
    private val http: HttpClient,
    private val endpoint: String = DEFAULT,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    /** Until when the server is left alone, after it said it was asked too often. */
    @Volatile private var quietUntil = Long.MIN_VALUE

    private val cache = object : LinkedHashMap<String, List<Suggestion>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Suggestion>>) = size > 30
    }

    /** Null when it could not be asked, which is not the same as nothing found. */
    suspend fun suggest(query: String, here: GeoPoint?): List<Suggestion>? {
        val text = query.trim()
        if (text.length < MIN_LETTERS) return emptyList()
        val near = here?.let { "&lat=%.1f&lon=%.1f&location_bias_scale=0.4".format(Locale.US, it.lat, it.lon) }.orEmpty()
        val key = text + near
        synchronized(cache) { cache[key] }?.let { return it }
        if (clock() < quietUntil) return null
        val (status, body) = try {
            http.send("$endpoint?limit=12$near&q=" + URLEncoder.encode(text, "UTF-8"), null)
        } catch (error: java.io.IOException) {
            return null
        }
        if (status == 429) quietUntil = clock() + QUIET_MS
        if (status != 200) return null
        return parse(body)?.also { synchronized(cache) { cache[key] = it } }
    }

    internal fun parse(body: String): List<Suggestion>? = try {
        val features = JSONObject(body).getJSONArray("features")
        val found = (0 until features.length()).mapNotNull { one(features.getJSONObject(it)) }
        // A station comes as itself and as every platform: one row for one name at one place.
        found.filterIndexed { index, each ->
            found.take(index).none { it.name == each.name && Geo.distance(it.place.point, each.place.point) < SAME_M }
        }.take(MAX)
    } catch (error: JSONException) {
        null
    }

    private fun one(feature: JSONObject): Suggestion? {
        val at = feature.optJSONObject("geometry")?.optJSONArray("coordinates") ?: return null
        val point = GeoPoint(at.optDouble(1), at.optDouble(0)).takeIf { it.isValid } ?: return null
        val facts = feature.optJSONObject("properties") ?: return null
        fun fact(name: String) = facts.optString(name).takeIf { it.isNotBlank() }
        val street = listOfNotNull(fact("housenumber"), fact("street")).joinToString(" ").ifEmpty { null }
        val name = fact("name") ?: street ?: return null
        val label = listOfNotNull(name, street, fact("district"), fact("city") ?: fact("county"), fact("state")).distinct()
        return Suggestion(Destination(point, label.joinToString(", ")), fact("osm_value"),
            osmId = Suggestion.osmId(facts.optString("osm_type"), facts.optLong("osm_id")))
    }

    companion object {
        const val DEFAULT = "https://photon.komoot.io/api/"
        const val MIN_LETTERS = 2
        const val PAUSE_MS = 300L
        private const val QUIET_MS = 60_000L
        private const val MAX = 8
        private const val SAME_M = 400.0

        /** The places in [saved] whose name or address holds [query], those that start with it first. */
        fun matching(saved: List<Destination>, query: String): List<Destination> {
            val text = query.trim()
            if (text.isEmpty()) return saved
            return saved.filter { it.label.contains(text, ignoreCase = true) }
                .sortedBy { !it.label.startsWith(text, ignoreCase = true) }
        }
    }
}
