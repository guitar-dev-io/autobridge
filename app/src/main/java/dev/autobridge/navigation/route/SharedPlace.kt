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
    private const val MOST_HOPS = 4
    private const val TIMEOUT_MS = 8_000

    /** [redirect] answers with where a link forwards to, or null. */
    suspend fun find(text: String, redirect: suspend (String) -> String? = ::location): String? {
        var link = LINK.find(text)?.value?.trimEnd('.', ',', ')')
        var hops = 0
        while (link != null && isShort(link) && hops++ < MOST_HOPS) link = redirect(link)
        link?.let(::place)?.let { return it }
        // The words shared with the link name the place when the link does not.
        return text.lineSequence().map { LINK.replace(it, "").trim() }.firstOrNull { it.isNotEmpty() }
    }

    /** Position first: a name may be found in another town. */
    fun place(link: String): String? = coordinates(link) ?: MapsHandoff.destinationFromLink(link) ?: MapsHandoff.destinationFromPage(link)

    /** "lat,lon" as Google, Apple and OpenStreetMap links carry it. Not the "@" of a Google link: that is the middle of the screen. */
    private fun coordinates(link: String): String? {
        val uri = runCatching { URI(link) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null
        val query = uri.rawQuery.orEmpty().split('&').associate { it.substringBefore('=') to it.substringAfter('=', "").replace("%2C", ",", ignoreCase = true) }
        val found = when {
            host.contains("google.") -> PIN.findAll(link).lastOrNull()?.let { "${it.groupValues[1]},${it.groupValues[2]}" }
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
