package dev.autobridge.navigation.route

import android.content.Context
import dev.autobridge.R
import dev.autobridge.navigation.offline.OfflineRegions
import dev.autobridge.navigation.offline.OfflineStatus

/** The one line that says what the session is doing, or what went wrong. */
object RouteStatus {
    /** A region that is there but unreadable needs another remedy than one that is not there. */
    private val damaged get() = !OfflineRegions.state.value.damaged.isNullOrEmpty()

    fun error(context: Context, error: RoutingError): String = context.getString(
        when (error) {
            RoutingError.NOT_CONFIGURED ->
                if (damaged) R.string.offline_error_damaged else R.string.route_error_not_configured
            RoutingError.NETWORK -> R.string.route_error_network
            RoutingError.NO_ROUTE -> R.string.route_error_no_route
            RoutingError.BAD_RESPONSE -> R.string.route_error_bad_response
            RoutingError.RATE_LIMITED -> R.string.route_error_rate_limited
            RoutingError.SERVER -> R.string.route_error_server
            RoutingError.NO_OFFLINE_DATA -> when {
                damaged -> R.string.offline_error_damaged
                !OfflineRegions.online -> R.string.offline_error_no_network
                RouteSettings.current().let { it.routingMode == RoutingMode.AUTO && it.endpoint.isNotEmpty() } -> R.string.offline_error_no_server
                else -> R.string.offline_error_no_region
            }
            RoutingError.OFFLINE_DAMAGED -> R.string.offline_error_damaged
            RoutingError.TIMEOUT -> R.string.offline_error_timeout
        }
    )

    /** The same for a place search, which has nothing to do with the downloaded roads. */
    fun searchError(context: Context, error: RoutingError): String =
        if (error == RoutingError.NOT_CONFIGURED) context.getString(R.string.route_error_not_configured) else error(context, error)

    fun line(context: Context, texts: NavTexts, state: SessionState, fix: LocationFix?): String? = when {
        !LocationFeed.permitted(context) -> context.getString(R.string.route_need_location)
        NativeNavigation.autoDrive.value && state.phase == SessionPhase.ACTIVE -> context.getString(R.string.route_simulating)
        !LocationFeed.enabled(context) -> context.getString(R.string.route_location_off)
        // Never had GPS on this trip: it is being waited for, not lost.
        state.gpsLost && state.progress == null ->
            context.getString(if (fix == null) R.string.route_waiting_gps else R.string.route_approximate)
        state.gpsLost -> context.getString(R.string.route_gps_lost)
        state.phase == SessionPhase.ACTIVE && state.progress?.estimated == true -> context.getString(R.string.route_estimated)
        state.error != null -> error(context, state.error!!)
        state.phase == SessionPhase.ROUTING -> context.getString(R.string.route_routing)
        state.phase == SessionPhase.PREVIEW -> state.route?.let {
            context.getString(R.string.route_preview, state.selected + 1, state.routes.size,
                texts.duration(it.durationSec), texts.distance(it.distanceM)) +
                OfflineStatus.source(context, it)?.let { source -> " · $source" }.orEmpty()
        }
        state.rerouting -> context.getString(R.string.route_rerouting)
        state.progress?.offRoute == true -> context.getString(R.string.route_off_route)
        // Said once, at the start of the route it is about.
        state.phase == SessionPhase.ACTIVE && state.route?.fallback == true && (state.progress?.traveledM ?: 0.0) < 300 ->
            OfflineStatus.source(context, state.route!!)
        fix == null -> context.getString(R.string.route_waiting_gps)
        fix.estimated -> context.getString(R.string.route_estimated)
        fix.coarse -> context.getString(R.string.route_approximate)
        else -> null
    }
}
