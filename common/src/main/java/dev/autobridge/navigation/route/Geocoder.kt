package dev.autobridge.navigation.route

import dev.autobridge.navigation.search.PlaceDetails
import java.net.URLEncoder
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException

/**
 * Destination search. Coordinates are read locally; anything else goes to a Nominatim server,
 * only when the user presses search (its public policy forbids autocomplete) and never more than
 * once a second. With the query goes the region the phone is in, to about ten kilometres, so that
 * the same name abroad does not come first; [nearby] sends the area to about one.
 */
class NominatimGeocoder(
    private val endpoint: String,
    private val http: HttpClient,
    private val language: String,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private val gate = Mutex()
    private var lastMs: Long? = null
    private val cache = object : LinkedHashMap<String, List<Suggestion>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Suggestion>>) = size > 20
    }
    private val known = object : LinkedHashMap<String, PlaceDetails>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PlaceDetails>) = size > 50
    }

    suspend fun search(query: String, here: GeoPoint? = null): List<Destination> = find(query, here).map { it.place }

    /** [search] with what kind of place each is. Without [deeper] the server is asked once, never twice. */
    suspend fun find(query: String, here: GeoPoint? = null, deeper: Boolean = true): List<Suggestion> {
        val text = query.trim()
        if (text.isEmpty()) return emptyList()
        coordinates(text)?.let { return listOf(Suggestion(Destination(it, text))) }
        if (ValhallaRoutingProvider.hostOf(endpoint) == null) throw RoutingException(RoutingError.NOT_CONFIGURED)
        val words = "&q=" + URLEncoder.encode(text, "UTF-8")
        if (here == null) return request(text, words)
        val box = box(here, 10, REGION)
        val found = request("$text@$box", "$words&viewbox=$box")
        if (found.size >= FEW || !deeper) return found
        // "Siam" finds the country and stops; the shops and stations of that name need asking for.
        val local = try {
            request("$text@$box!", "$words&viewbox=$box&bounded=1&layer=poi,railway")
        } catch (error: RoutingException) {
            emptyList()
        }
        return (local + found).distinctBy { it.place.label }
    }

    /**
     * Places of one OpenStreetMap kind ("fuel", "cafe") round [here], nearest first. The box is
     * rounded to about a kilometre, so the server learns the area and not the spot. One without a
     * name of its own is called [unnamed], not by the street it stands on.
     */
    suspend fun nearby(kind: String, here: GeoPoint, unnamed: String? = null): List<Destination> =
        findNearby(kind, here, unnamed).map { it.place }

    /** [nearby] with the servers' identities, so that the same place from elsewhere is known. */
    suspend fun findNearby(kind: String, here: GeoPoint, unnamed: String? = null): List<Suggestion> {
        if (ValhallaRoutingProvider.hostOf(endpoint) == null) throw RoutingException(RoutingError.NOT_CONFIGURED)
        val box = box(here, 100, BOX)
        val found = request("$kind@$box", "&bounded=1&viewbox=$box&q=" + URLEncoder.encode("[$kind]", "UTF-8"), unnamed = unnamed)
        return found.sortedBy { Geo.distance(here, it.place.point) }
    }

    /** A box round [here] once it is rounded to one part in [parts] of a degree. */
    private fun box(here: GeoPoint, parts: Int, half: Double): String {
        val lat = Math.round(here.lat * parts) / parts.toDouble()
        val lon = Math.round(here.lon * parts) / parts.toDouble()
        return "%.2f,%.2f,%.2f,%.2f".format(java.util.Locale.US, lon - half, lat + half, lon + half, lat - half)
    }

    /** What is at [point], for a pin the user dropped; null when the server knows nothing there. */
    suspend fun reverse(point: GeoPoint): Destination? = at(point)?.let { Destination(point, it.place.label) }

    /** [reverse] with the server's own identity of what is there. */
    suspend fun at(point: GeoPoint): Suggestion? {
        if (ValhallaRoutingProvider.hostOf(endpoint) == null) return null
        val lat = "%.5f".format(java.util.Locale.US, point.lat)
        val lon = "%.5f".format(java.util.Locale.US, point.lon)
        return request("@$lat,$lon", "&zoom=18&lat=$lat&lon=$lon", "reverse").firstOrNull()
    }

    /** Hours, phone and website of the place called [osmId]; null when the server does not know it. */
    suspend fun details(osmId: String): PlaceDetails? {
        if (ValhallaRoutingProvider.hostOf(endpoint) == null) return null
        return gate.withLock {
            known[osmId] ?: PlaceDetails.parse(send("lookup", "&extratags=1&osm_ids=" + URLEncoder.encode(osmId, "UTF-8")))
                ?.also { known[osmId] = it }
        }
    }

    private suspend fun request(key: String, query: String, path: String = "search", unnamed: String? = null): List<Suggestion> {
        return gate.withLock {
            cache[key] ?: parse(send(path, "&limit=8$query"), unnamed).also { cache[key] = it }
        }
    }

    /** One question to the server, a second after the last. Only with [gate] held. */
    private suspend fun send(path: String, query: String): String {
        lastMs?.let { delay((1_000L - (clock() - it)).coerceAtLeast(0L)) }
        lastMs = clock()
        val url = endpoint.trimEnd('/') + "/$path?format=jsonv2&accept-language=" + URLEncoder.encode(language, "UTF-8") + query
        val (status, body) = try {
            http.send(url, null)
        } catch (error: java.io.IOException) {
            throw RoutingException(RoutingError.NETWORK, error.message)
        }
        when {
            status == 429 -> throw RoutingException(RoutingError.RATE_LIMITED)
            status != 200 -> throw RoutingException(RoutingError.SERVER, "HTTP $status")
        }
        return body
    }

    internal fun parse(body: String, unnamed: String? = null): List<Suggestion> = try {
        // A reverse lookup answers with one object, or one saying it found nothing.
        val list = if (body.trimStart().startsWith("{")) JSONArray().apply {
            org.json.JSONObject(body).takeIf { it.has("lat") }?.let { put(it) }
        } else JSONArray(body)
        (0 until list.length()).mapNotNull { i ->
            val item = list.getJSONObject(i)
            val point = GeoPoint(item.getString("lat").toDouble(), item.getString("lon").toDouble())
            val label = item.optString("display_name").let { address ->
                if (unnamed != null && address.isNotBlank() && item.has("name") && item.optString("name").isBlank()) "$unnamed, $address" else address
            }
            Suggestion(Destination(point, label), item.optString("type").ifEmpty { null },
                osmId = Suggestion.osmId(item.optString("osm_type"), item.optLong("osm_id")))
                .takeIf { point.isValid && label.isNotBlank() }
        }
    } catch (error: JSONException) {
        throw RoutingException(RoutingError.BAD_RESPONSE, error.message)
    } catch (error: NumberFormatException) {
        throw RoutingException(RoutingError.BAD_RESPONSE, error.message)
    }

    companion object {
        /** Half the side of the nearby box, in degrees: about five kilometres. */
        private const val BOX = 0.05

        /** The same for the region a typed search prefers: about fifty kilometres. */
        private const val REGION = 0.5

        /** Fewer matches than this, and the region is searched on its own too. */
        private const val FEW = 3

        private val PAIR = Regex("""^\s*(-?\d{1,2}(?:\.\d+)?)\s*[, ]\s*(-?\d{1,3}(?:\.\d+)?)\s*(?:\(.*\))?\s*$""")

        /** "13.7563, 100.5018" as a position, or null; a geo link's "(name)" may follow. */
        fun coordinates(text: String): GeoPoint? {
            val match = PAIR.matchEntire(text) ?: return null
            return GeoPoint(match.groupValues[1].toDouble(), match.groupValues[2].toDouble()).takeIf { it.isValid }
        }
    }
}
