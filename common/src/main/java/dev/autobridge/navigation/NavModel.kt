package dev.autobridge.navigation

/**
 * The navigation data every surface draws, whichever app or engine it came from. Pure Kotlin.
 *
 * A field that could not be read is null and stays null: nothing here is estimated or filled in.
 */
enum class NavProviderId(val label: String) {
    GOOGLE_MAPS("Google Maps"),
    /** This app's own route from a Valhalla server over OpenStreetMap data. */
    VALHALLA("Valhalla · OSM")
}

enum class NavStatus {
    /** Nothing is navigating. */
    NO_NAVIGATION,
    /** The listener is starting, or a navigation notification is there with nothing readable yet. */
    WAITING,
    ACTIVE,
    /** Only when the provider said so. */
    REROUTING,
    ARRIVED,
    ENDED,
    PERMISSION_REQUIRED,
    PROVIDER_UNAVAILABLE,
    /** No update for too long: the old guidance is dropped. */
    STALE,
    /** AutoBridge's own trip without a position: nothing to do but wait. */
    NO_GPS
}

enum class Maneuver {
    STRAIGHT, TURN_LEFT, TURN_RIGHT, SLIGHT_LEFT, SLIGHT_RIGHT, SHARP_LEFT, SHARP_RIGHT,
    KEEP_LEFT, KEEP_RIGHT, UTURN, ROUNDABOUT, EXIT, MERGE, DESTINATION,
    // The side is known from a route; plain UTURN and EXIT are for words that do not say it.
    UTURN_LEFT, UTURN_RIGHT, EXIT_LEFT, EXIT_RIGHT
}

/** A distance as the provider wrote it ([text]) and what that comes to in [meters]. */
data class NavDistance(val meters: Double, val text: String)

/** The provider's own maneuver picture. Equal by [fingerprint], so a repeat is not a change. */
class NavIcon(val fingerprint: Long, val payload: Any) {
    override fun equals(other: Any?) = other is NavIcon && other.fingerprint == fingerprint
    override fun hashCode() = fingerprint.hashCode()
}

/** One lane before a turn: where its arrows point, and which of them the route takes, if any. */
data class NavLane(val directions: List<Maneuver>, val recommended: Maneuver? = null)

data class NavInfo(
    val provider: NavProviderId,
    val instruction: String? = null,
    val maneuver: Maneuver? = null,
    val nextDistance: NavDistance? = null,
    val roadName: String? = null,
    val remainingDistance: NavDistance? = null,
    val remainingDurationSec: Long? = null,
    val remainingDurationText: String? = null,
    /** Arrival time exactly as the provider wrote it, in the provider's locale. */
    val etaText: String? = null,
    val roundaboutExit: Int? = null,
    /** The side and number of an exit, in words; null for any other turn. */
    val exitLabel: String? = null,
    val icon: NavIcon? = null,
    /** Left to right, only while the turn they belong to is near. Empty when the map does not say. */
    val lanes: List<NavLane> = emptyList(),
    /** The posted limit where the vehicle is; null where the map does not say. */
    val speedLimitKmh: Int? = null,
    val rerouting: Boolean = false,
    val arrived: Boolean = false
) {
    /** Whether there is any guidance here worth calling "active". */
    val hasGuidance: Boolean get() = maneuver != null || nextDistance != null || rerouting || arrived
}

/**
 * What a surface draws. [info] is only set while it can be trusted: ACTIVE, REROUTING and ARRIVED.
 * [updatedAtMs] is when the content last changed, on the elapsed-realtime clock.
 */
data class NavState(
    val status: NavStatus = NavStatus.NO_NAVIGATION,
    val info: NavInfo? = null,
    val updatedAtMs: Long = 0L
) {
    /** A trip is on screen or just finished: what makes the home dashboard give the widget room. */
    val showsTrip: Boolean
        get() = status == NavStatus.ACTIVE || status == NavStatus.REROUTING ||
            status == NavStatus.ARRIVED || status == NavStatus.STALE || status == NavStatus.NO_GPS
}
