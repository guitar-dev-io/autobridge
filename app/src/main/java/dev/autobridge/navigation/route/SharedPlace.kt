package dev.autobridge.navigation.route

import dev.autobridge.browser.MapsHandoff
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The place in something shared from another app: a position where the link holds one, otherwise
 * words to search for. A shortened map link says nothing by itself, so the address it forwards to
 * is asked for; that is a plain web redirect, and the page behind it is never loaded.
 */
internal object SharedPlace {
    private val LINK = Regex("""(https?|geo|google\.navigation):[^\s<>"]+""")
    private val PIN = Regex("""!3d(-?\d{1,2}\.\d+)!4d(-?\d{1,3}\.\d+)""")
    private val GOOGLE = Regex("""(www\.)?google\.[a-z]{2,3}(\.[a-z]{2})?""")
    private const val MOST_HOPS = 4
    private const val TIMEOUT_MS = 8_000

    /**
     * [query] is a position or words to search for; [place] is set when it is a position.
     * [onlyForMaps] marks a Google Maps link without a position: searching the other maps for its
     * words can find the wrong place, so [query] is only to be handed to Google Maps.
     */
    class Found(val query: String, val place: Destination?, val onlyForMaps: Boolean = false)

    /** True when [text] holds a link to a place on a map, which belongs on ours and not in a browser. */
    fun isMapLink(text: String): Boolean {
        val link = LINK.find(text)?.value ?: return false
        if (link.startsWith("geo:") || link.startsWith("google.navigation:") || isShort(link)) return true
        val uri = runCatching { URI(link.trimEnd('.', ',', ')')) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return host == "maps.apple.com" || host.startsWith("maps.google.") || host.endsWith("openstreetmap.org") && coordinates(link) != null ||
            GOOGLE.matches(host) && uri.path.orEmpty().let { it == "/maps" || it.startsWith("/maps/") }
    }

    suspend fun find(text: String, redirect: suspend (String) -> String? = ::location): String? = read(text, redirect)?.query

    /** [redirect] answers with where a link forwards to, or null. */
    suspend fun read(text: String, redirect: suspend (String) -> String? = ::location): Found? {
        var link = LINK.find(text)?.value?.trimEnd('.', ',', ')')
        var hops = 0
        while (link != null && isShort(link) && hops++ < MOST_HOPS) link = redirect(link)
        // The words shared with the link name the place when the link does not.
        val words = text.lineSequence().map { LINK.replace(it, "").trim() }.firstOrNull { it.isNotEmpty() }
        val query = link?.let(::place) ?: words ?: return null
        val name = link?.let(MapsHandoff::destinationFromPage)?.takeIf { NominatimGeocoder.coordinates(it) == null } ?: words
        val place = NominatimGeocoder.coordinates(query)?.let { Destination(it, name ?: query) }
        return Found(query, place, onlyForMaps = place == null && link != null && isGoogleMaps(link))
    }

    private fun isGoogleMaps(link: String): Boolean {
        val uri = runCatching { URI(link) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return (uri.scheme == "https" || uri.scheme == "http") && (host.startsWith("maps.google.") ||
            GOOGLE.matches(host) && uri.path.orEmpty().let { it == "/maps" || it.startsWith("/maps/") })
    }

    /** Position first: a name may be found in another town. */
    fun place(link: String): String? = coordinates(link) ?: MapsHandoff.destinationFromLink(link) ?: MapsHandoff.destinationFromPage(link)

    /** "lat,lon" as Google, Apple and OpenStreetMap links carry it. Not the "@" of a Google link: that is the middle of the screen. */
    private fun coordinates(link: String): String? {
        val uri = runCatching { URI(link) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null
        val query = uri.rawQuery.orEmpty().split('&').associate { it.substringBefore('=') to it.substringAfter('=', "").replace("%2C", ",", ignoreCase = true) }
        val found = when {
            // A route that ends at a bare point has no pin for its end: the last pin is an earlier stop's.
            host.contains("google.") -> uri.path.orEmpty().takeIf { "/dir/" in it }
                ?.let { MapsHandoff.destinationFromPage(link) }?.takeIf { NominatimGeocoder.coordinates(it) != null }
                ?: PIN.findAll(link).lastOrNull()?.let { "${it.groupValues[1]},${it.groupValues[2]}" }
            host == "maps.apple.com" -> query["coordinate"] ?: query["ll"]
            host.endsWith("openstreetmap.org") -> query["mlat"]?.let { lat -> query["mlon"]?.let { lon -> "$lat,$lon" } }
            else -> null
        } ?: return null
        return found.takeIf { NominatimGeocoder.coordinates(it) != null }
    }

    fun isShort(link: String): Boolean {
        val uri = runCatching { URI(link) }.getOrNull() ?: return false
        if (uri.scheme != "https" && uri.scheme != "http") return false
        val host = uri.host?.lowercase() ?: return false
        return host == "maps.app.goo.gl" || host == "goo.gl" && uri.path.orEmpty().startsWith("/maps")
    }

    private suspend fun location(link: String): String? = withContext(Dispatchers.IO) {
        try {
            // Asked over HTTPS even when it was shared without.
            val connection = URL(link.replaceFirst("http://", "https://")).openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.setRequestProperty("User-Agent", "AutoBridge")
                connection.getHeaderField("Location").takeIf { connection.responseCode in 300..399 }
            } finally {
                connection.disconnect()
            }
        } catch (error: IOException) {
            null
        }
    }
}
