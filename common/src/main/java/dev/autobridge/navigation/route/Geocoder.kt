package dev.autobridge.navigation.route

import java.net.URLEncoder
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException

/**
 * Destination search. Coordinates are read locally; anything else goes to a Nominatim server,
 * only when the user presses search (its public policy forbids autocomplete) and never more than
 * once a second. The query is sent, the phone's position is not.
 */
class NominatimGeocoder(
    private val endpoint: String,
    private val http: HttpClient,
    private val language: String,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private val gate = Mutex()
    private var lastMs: Long? = null
    private val cache = object : LinkedHashMap<String, List<Destination>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Destination>>) = size > 20
    }

    suspend fun search(query: String): List<Destination> {
        val text = query.trim()
        if (text.isEmpty()) return emptyList()
        coordinates(text)?.let { return listOf(Destination(it, text)) }
        if (ValhallaRoutingProvider.hostOf(endpoint) == null) throw RoutingException(RoutingError.NOT_CONFIGURED)
        return gate.withLock {
            cache[text]?.let { return@withLock it }
            lastMs?.let { delay((1_000L - (clock() - it)).coerceAtLeast(0L)) }
            lastMs = clock()
            val url = endpoint.trimEnd('/') + "/search?format=jsonv2&limit=8&accept-language=" +
                URLEncoder.encode(language, "UTF-8") + "&q=" + URLEncoder.encode(text, "UTF-8")
            val (status, body) = try {
                http.send(url, null)
            } catch (error: java.io.IOException) {
                throw RoutingException(RoutingError.NETWORK, error.message)
            }
            when {
                status == 429 -> throw RoutingException(RoutingError.RATE_LIMITED)
                status != 200 -> throw RoutingException(RoutingError.SERVER, "HTTP $status")
            }
            parse(body).also { cache[text] = it }
        }
    }

    internal fun parse(body: String): List<Destination> = try {
        val list = JSONArray(body)
        (0 until list.length()).mapNotNull { i ->
            val item = list.getJSONObject(i)
            val point = GeoPoint(item.getString("lat").toDouble(), item.getString("lon").toDouble())
            val label = item.optString("display_name")
            Destination(point, label).takeIf { point.isValid && label.isNotBlank() }
        }
    } catch (error: JSONException) {
        throw RoutingException(RoutingError.BAD_RESPONSE, error.message)
    } catch (error: NumberFormatException) {
        throw RoutingException(RoutingError.BAD_RESPONSE, error.message)
    }

    companion object {
        private val PAIR = Regex("""^\s*(-?\d{1,2}(?:\.\d+)?)\s*[, ]\s*(-?\d{1,3}(?:\.\d+)?)\s*$""")

        /** "13.7563, 100.5018" as a position, or null. */
        fun coordinates(text: String): GeoPoint? {
            val match = PAIR.matchEntire(text) ?: return null
            return GeoPoint(match.groupValues[1].toDouble(), match.groupValues[2].toDouble()).takeIf { it.isValid }
        }
    }
}
