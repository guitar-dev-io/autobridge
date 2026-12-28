package dev.autobridge.navigation.provider

import dev.autobridge.navigation.route.Destination
import dev.autobridge.navigation.route.GeoPoint
import java.util.Locale

/** Which app guides a trip. [AUTOBRIDGE] is the app's own engine and map, and what the other falls back to. */
enum class MapsProvider {
    AUTOBRIDGE,
    /** The ordinary Google Maps app. */
    GOOGLE_MAPS
}

enum class ProviderStatus {
    NOT_INSTALLED, AVAILABLE,
    /** It opened and stayed open when AutoBridge last handed it a trip. */
    RUNNING,
    /** It closed right after opening twice in a row, and is left alone until the user tries again. */
    ERROR;

    /** Whether a trip may be handed over. */
    val usable: Boolean get() = this == AVAILABLE || this == RUNNING
}

/** What the phone says about a provider's app. */
data class ProviderFacts(
    val installed: Boolean,
    /** Its map screen takes a destination link. */
    val opensLinks: Boolean,
    val paused: Boolean = false,
    val running: Boolean = false
)

object ProviderRules {
    fun status(facts: ProviderFacts): ProviderStatus = when {
        !facts.installed -> ProviderStatus.NOT_INSTALLED
        facts.paused || !facts.opensLinks -> ProviderStatus.ERROR
        facts.running -> ProviderStatus.RUNNING
        else -> ProviderStatus.AVAILABLE
    }

    /** The provider a trip really goes to: AutoBridge's own whenever the chosen one is not ready. */
    fun effective(chosen: MapsProvider, status: (MapsProvider) -> ProviderStatus): MapsProvider =
        if (chosen == MapsProvider.AUTOBRIDGE || status(chosen).usable) chosen else MapsProvider.AUTOBRIDGE
}

/** The links Google Maps documents for starting guidance. */
object HandoffLink {
    fun of(destination: Destination, stops: List<Destination> = emptyList()): String =
        if (stops.isEmpty()) "google.navigation:q=${point(destination.point, ",")}"
        // Only the web form of the link takes stops.
        else "https://www.google.com/maps/dir/?api=1&destination=${point(destination.point, "%2C")}" +
            "&waypoints=${stops.joinToString("%7C") { point(it.point, "%2C") }}&travelmode=driving&dir_action=navigate"

    private fun point(at: GeoPoint, comma: String) = "%.6f%s%.6f".format(Locale.US, at.lat, comma, at.lon)
}

/**
 * Tells from this app's own screen whether another app opened and stayed open: Android does not
 * say when some other app crashes, but the screen that opened it comes back.
 */
class HandoffWatch(private val startedAtMs: Long) {
    enum class Result { WAITING, OPENED, FAILED }

    private var covered = false
    var result = Result.WAITING
        private set

    /** This app's screen went behind the other one. */
    fun onPaused() {
        if (result == Result.WAITING) covered = true
    }

    fun onResumed(): Result {
        if (result == Result.WAITING && covered) result = Result.FAILED
        return result
    }

    fun tick(nowMs: Long): Result {
        val waited = nowMs - startedAtMs
        if (result == Result.WAITING) {
            if (!covered && waited >= COVER_MS) result = Result.FAILED
            else if (covered && waited >= SETTLE_MS) result = Result.OPENED
        }
        return result
    }

    companion object {
        /** By when the other app must have come in front. */
        const val COVER_MS = 4_000L
        /** How long it has to stay there to count as opened. */
        const val SETTLE_MS = 8_000L
    }
}
