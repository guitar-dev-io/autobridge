package dev.autobridge.navigation.search

import dev.autobridge.navigation.route.Destination
import dev.autobridge.navigation.route.GeoPoint
import dev.autobridge.navigation.route.HttpClient
import dev.autobridge.navigation.route.PlaceSource
import dev.autobridge.navigation.route.Suggestion
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Suggestions and search from the endpoints the google.com/maps page itself uses, without a key or
 * an account. Only when the user switched it on: Google's terms do not allow it (docs/SEARCH.md).
 * The endpoints are undocumented and the answers are arrays read by position, so anything that does
 * not look as expected is no answer, and after a refusal Google is left alone for a while. A block
 * is never worked round.
 *
 * With a question go the words, the language and the position, to about a kilometre.
 */
class GooglePlaces(
    private val http: HttpClient,
    private val language: () -> String,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    /** Until when Google is not asked. */
    @Volatile private var quietUntil = Long.MIN_VALUE

    private val cache = object : LinkedHashMap<String, List<Suggestion>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Suggestion>>) = size > 30
    }

    /** In Google's order. Null when it could not be asked or did not answer as expected. */
    suspend fun search(query: String, here: GeoPoint?): List<Suggestion>? =
        ask("https://www.google.com/search?tbm=map", query, here, SEARCH_MS, ::parseSearch)

    /** [search] for words still being typed. */
    suspend fun suggest(query: String, here: GeoPoint?): List<Suggestion>? =
        ask("https://www.google.com/s?tbm=map&suggest=p&gs_ri=maps", query, here, SUGGEST_MS, ::parseSuggest)

    private suspend fun ask(
        base: String,
        query: String,
        here: GeoPoint?,
        patience: Long,
        parse: (String) -> List<Suggestion>?
    ): List<Suggestion>? {
        val at = here ?: UNKNOWN
        // The view the page would send: span in metres, centre, window size, and at most 20 results.
        val view = "!4m9!1m3!1d115770!2d%.2f!3d%.2f!2m0!3m2!1i1200!2i717!4f13.1!7i20!10b1".format(Locale.US, at.lon, at.lat)
        val url = "$base&hl=${encode(language())}&gl=th&oe=utf-8&pb=$view&q=${encode(query)}"
        synchronized(cache) { cache[url] }?.let { return it }
        if (clock() < quietUntil) return null
        val answer = try {
            withTimeoutOrNull(patience) { http.send(url, null) }
        } catch (error: IOException) {
            null
        }
        if (answer == null) return quiet(FAILED_MS)
        val (status, body) = answer
        if (status != 200) return quiet(if (status == 429 || status == 403 || status == 503) BLOCKED_MS else FAILED_MS)
        // A captcha or consent page comes as an ordinary 200, and fails here.
        val found = parse(body) ?: return quiet(BLOCKED_MS)
        synchronized(cache) { cache[url] = found }
        return found
    }

    private fun quiet(ms: Long): Nothing? {
        quietUntil = clock() + ms
        return null
    }

    private fun encode(text: String) = URLEncoder.encode(text, "UTF-8")

    internal fun parseSearch(body: String): List<Suggestion>? {
        val entries = rows(body)?.mapNotNull { it.at(14) } ?: return null
        val found = entries.map { entry ->
            val name = entry.at(11)
            val address = entry.at(39) as? String
                // Else the line that has the name in front of the address.
                ?: (entry.at(18) as? String)?.removePrefix("$name")?.trimStart(',', ' ')
            place(name, address, entry.at(9, 2), entry.at(9, 3))
        }
        // Every place found has a position; none at all means the positions have moved.
        return collect(found)?.takeIf { it.isNotEmpty() || entries.isEmpty() }
    }

    internal fun parseSuggest(body: String): List<Suggestion>? {
        val found = rows(body)?.mapNotNull { it.at(22) }?.map { entry ->
            place(entry.at(1, 0), entry.at(2, 0) as? String, entry.at(11, 2), entry.at(11, 3))
        } ?: return null
        return collect(found)
    }

    /** The result rows; none when Google found nothing, null when this is not an answer of Google's. */
    private fun rows(body: String): List<Any>? {
        if (!body.startsWith(PREFIX)) return null
        val top = try {
            JSONArray(body.substring(PREFIX.length)).at(0)
        } catch (error: JSONException) {
            return null
        }
        // The words asked come back first.
        if (top.at(0) !is String) return null
        val rows = top.at(1) ?: return emptyList()
        if (rows !is JSONArray) return null
        return (0 until rows.length()).mapNotNull { rows.at(it) }
    }

    /** What one row says; [Row.None] for one without a position, such as "see branches". */
    private fun place(name: Any?, address: String?, lat: Any?, lon: Any?): Row {
        if (name !is String || name.isBlank()) return Row.Broken
        if (lat == null && lon == null) return Row.None
        if (lat !is Number || lon !is Number) return Row.Broken
        val point = GeoPoint(lat.toDouble(), lon.toDouble())
        if (!point.isValid) return Row.Broken
        // A label's first comma ends the name.
        val label = listOfNotNull(name.replace(", ", " "), address?.takeIf { it.isNotBlank() }).joinToString(", ")
        return Row.Place(Suggestion(Destination(point, label), source = PlaceSource.GOOGLE))
    }

    private fun collect(rows: List<Row>): List<Suggestion>? =
        if (Row.Broken in rows) null else rows.filterIsInstance<Row.Place>().map { it.found }

    private sealed interface Row {
        data class Place(val found: Suggestion) : Row
        object None : Row
        object Broken : Row
    }

    /** The value at [path] in nested arrays; null where there is none. */
    private fun Any?.at(vararg path: Int): Any? =
        path.fold(this) { node, index -> (node as? JSONArray)?.opt(index)?.takeUnless { it == JSONObject.NULL } }

    private companion object {
        const val PREFIX = ")]}'"
        const val SEARCH_MS = 6_000L
        const val SUGGEST_MS = 3_000L
        const val BLOCKED_MS = 30 * 60_000L
        const val FAILED_MS = 60_000L

        /** Bangkok, for a question asked before there is a position. */
        val UNKNOWN = GeoPoint(13.75, 100.50)
    }
}
