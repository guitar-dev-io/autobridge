package dev.autobridge.navigation.route

import java.net.URLEncoder
import java.util.Locale
import org.json.JSONException
import org.json.JSONObject

/** A place offered while the user types. [kind] is its OpenStreetMap value ("fuel", "station"), for a picture. */
data class Suggestion(val place: Destination, val kind: String? = null)

/**
 * Suggestions while typing, from Photon: a search over OpenStreetMap that is made for it, which
 * Nominatim's public server forbids. It learns the letters typed and the region the phone is in,
 * rounded to about ten kilometres so that near places come first. The caller waits for a pause in
 * the typing and cancels a question that is no longer wanted.
 */
class PlaceSuggester(private val http: HttpClient, private val endpoint: String = DEFAULT) {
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
        val (status, body) = try {
            http.send("$endpoint?limit=12$near&q=" + URLEncoder.encode(text, "UTF-8"), null)
        } catch (error: java.io.IOException) {
            return null
        }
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

    private val Suggestion.name get() = place.label.substringBefore(", ")

    private fun one(feature: JSONObject): Suggestion? {
        val at = feature.optJSONObject("geometry")?.optJSONArray("coordinates") ?: return null
        val point = GeoPoint(at.optDouble(1), at.optDouble(0)).takeIf { it.isValid } ?: return null
        val facts = feature.optJSONObject("properties") ?: return null
        fun fact(name: String) = facts.optString(name).takeIf { it.isNotBlank() }
        val street = listOfNotNull(fact("housenumber"), fact("street")).joinToString(" ").ifEmpty { null }
        val name = fact("name") ?: street ?: return null
        val label = listOfNotNull(name, street, fact("district"), fact("city") ?: fact("county"), fact("state")).distinct()
        return Suggestion(Destination(point, label.joinToString(", ")), fact("osm_value"))
    }

    companion object {
        const val DEFAULT = "https://photon.komoot.io/api/"
        const val MIN_LETTERS = 2
        const val PAUSE_MS = 300L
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
