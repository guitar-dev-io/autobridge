package dev.autobridge.navigation.search

import dev.autobridge.navigation.route.GeoPoint
import dev.autobridge.navigation.route.NominatimGeocoder
import dev.autobridge.navigation.route.PlaceSuggester
import dev.autobridge.navigation.route.RoutingError
import dev.autobridge.navigation.route.RoutingException
import dev.autobridge.navigation.route.Suggestion
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Where a typed search goes. OpenStreetMap includes the downloaded map. In [HYBRID] Google is one
 * press further, in its own window: its terms do not let its places be mixed into another list or
 * drawn on this map (docs/SEARCH.md).
 */
enum class SearchMode { HYBRID, OSM, GOOGLE }

/** The names in the downloaded maps. */
interface OfflinePlaces {
    /** False while there is nothing downloaded to search. */
    val ready: Boolean
    suspend fun search(query: String, here: GeoPoint?, limit: Int): List<Suggestion>
    suspend fun nearby(kind: String, here: GeoPoint, limit: Int): List<Suggestion>
}

/** [offline] says that only the downloaded map could be asked. */
data class FoundPlaces(val places: List<Suggestion>, val offline: Boolean = false)

/**
 * One search over every source there is: Nominatim, which knows addresses, Photon, which forgives
 * and knows what is near, and the downloaded map, which needs no network. What several of them
 * know is shown once. With no answer from the servers the downloaded map answers alone.
 */
class PlaceSearch(
    private val geocoder: () -> NominatimGeocoder,
    private val suggester: PlaceSuggester,
    private val offline: OfflinePlaces,
    private val online: () -> Boolean,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    /** Until when Nominatim is left alone, after it said it was asked too often. */
    @Volatile private var quietUntil = Long.MIN_VALUE

    /** For a pressed Search. Throws only when no source could answer. */
    suspend fun search(query: String, here: GeoPoint?): FoundPlaces {
        val text = PlaceText.expand(query)
        if (text.isEmpty()) return FoundPlaces(emptyList())
        NominatimGeocoder.coordinates(text)?.let { return FoundPlaces(geocoder().find(text)) }
        val kind = PlaceKinds.of(query)
        if (kind != null && here != null) {
            val near = try {
                nearby(kind, here)
            } catch (error: RoutingException) {
                null // The word may still find something as a name.
            }
            if (near != null && near.places.isNotEmpty()) return near
        }
        return coroutineScope {
            val own = async { offline.search(text, here, LIMIT) }
            if (!online()) return@coroutineScope alone(own.await(), RoutingException(RoutingError.NETWORK))
            val named = async { ask { geocoder().find(text, here, deeper = false) } }
            val fuzzy = async { suggester.suggest(text, here) }
            val local = own.await()
            wait(local, named, fuzzy)
            val first = named.now()
            val second = fuzzy.now()
            if (first?.getOrNull() == null && second == null) {
                return@coroutineScope alone(local, first?.exceptionOrNull() as? RoutingException ?: RoutingException(RoutingError.NETWORK))
            }
            val found = PlaceRank.merge(text, here, listOf(first?.getOrNull().orEmpty(), second.orEmpty(), local), LIMIT)
            if (found.size >= FEW || first?.getOrNull() == null) return@coroutineScope FoundPlaces(found)
            // Hardly anything: the region is searched on its own too.
            val more = ask { geocoder().find(text, here) }.getOrNull().orEmpty()
            FoundPlaces(PlaceRank.merge(text, here, listOf(more, second.orEmpty(), local), LIMIT))
        }
    }

    /** While typing. Nominatim is never asked: its public server forbids it. Null when nothing could answer. */
    suspend fun suggest(query: String, here: GeoPoint?, network: Boolean): List<Suggestion>? = coroutineScope {
        val text = PlaceText.expand(query)
        if (text.length < PlaceSuggester.MIN_LETTERS) return@coroutineScope emptyList()
        val kind = PlaceKinds.of(query)
        if (kind != null && here != null) {
            offline.nearby(kind, here, OFFERS).ifEmpty { null }?.let { return@coroutineScope it }
        }
        val own = async { offline.search(text, here, OFFERS) }
        val asked = if (network && online()) async { suggester.suggest(text, here) } else null
        val local = own.await()
        // One list once, and not a second one under the finger.
        val far = if (asked == null) null else if (local.isEmpty()) asked.await() else withTimeoutOrNull(PATIENCE_TYPING_MS) { asked.await() }
        asked?.cancel()
        if (far == null && !offline.ready) return@coroutineScope null
        PlaceRank.merge(text, here, listOf(far.orEmpty(), local), OFFERS)
    }

    /** Places of one OpenStreetMap kind round [here]. [unnamed] is what one without a name is called. */
    suspend fun nearby(kind: String, here: GeoPoint, unnamed: String? = null): FoundPlaces = coroutineScope {
        val own = async { offline.nearby(kind, here, NEARBY) }
        if (!online()) return@coroutineScope alone(own.await(), RoutingException(RoutingError.NETWORK))
        val asked = async { ask { geocoder().findNearby(kind, here, unnamed) } }
        val local = own.await()
        wait(local, asked)
        val answer = asked.now()
        val far = answer?.getOrNull()
            ?: return@coroutineScope alone(local, answer?.exceptionOrNull() as? RoutingException ?: RoutingException(RoutingError.NETWORK))
        FoundPlaces(PlaceRank.nearest(here, listOf(far, local), NEARBY))
    }

    /** For a place the user opened. Null when nobody could say; the place is shown without. */
    suspend fun details(osmId: String): PlaceDetails? {
        if (!online() || clock() < quietUntil) return null
        return try {
            geocoder().details(osmId)
        } catch (error: RoutingException) {
            if (error.error == RoutingError.RATE_LIMITED) quietUntil = clock() + QUIET_MS
            null
        }
    }

    /** What the downloaded map says, or [error] when there is none to ask. */
    private fun alone(local: List<Suggestion>, error: RoutingException): FoundPlaces =
        if (offline.ready) FoundPlaces(local, offline = true) else throw error

    /** Waits for the servers; with something to show already, not for long. */
    private suspend fun wait(local: List<Suggestion>, vararg asked: Deferred<*>) {
        if (local.isEmpty()) asked.toList().awaitAll()
        else {
            withTimeoutOrNull(PATIENCE_MS) { asked.toList().awaitAll() }
            asked.forEach { it.cancel() }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun <T> Deferred<T>.now(): T? = if (isCompleted && !isCancelled) getCompleted() else null

    private suspend fun ask(question: suspend () -> List<Suggestion>): Result<List<Suggestion>> {
        if (clock() < quietUntil) return Result.failure(RoutingException(RoutingError.RATE_LIMITED))
        return try {
            Result.success(question())
        } catch (error: RoutingException) {
            if (error.error == RoutingError.RATE_LIMITED) quietUntil = clock() + QUIET_MS
            Result.failure(error)
        }
    }

    private companion object {
        const val LIMIT = 12
        const val NEARBY = 15
        const val OFFERS = 8
        const val FEW = 3
        const val PATIENCE_MS = 6_000L
        const val PATIENCE_TYPING_MS = 1_500L
        const val QUIET_MS = 60_000L
    }
}
