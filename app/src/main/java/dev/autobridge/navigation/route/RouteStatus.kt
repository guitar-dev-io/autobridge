package dev.autobridge.navigation.route

import android.content.Context
import dev.autobridge.R

/** The one line that says what the session is doing, or what went wrong. */
object RouteStatus {
    fun error(context: Context, error: RoutingError): String = context.getString(
        when (error) {
            RoutingError.NOT_CONFIGURED -> R.string.route_error_not_configured
            RoutingError.NETWORK -> R.string.route_error_network
            RoutingError.NO_ROUTE -> R.string.route_error_no_route
            RoutingError.BAD_RESPONSE -> R.string.route_error_bad_response
            RoutingError.RATE_LIMITED -> R.string.route_error_rate_limited
            RoutingError.SERVER -> R.string.route_error_server
        }
    )

    fun line(context: Context, texts: NavTexts, state: SessionState, fix: LocationFix?): String? = when {
        !LocationFeed.permitted(context) -> context.getString(R.string.route_need_location)
        NativeNavigation.autoDrive.value && state.phase == SessionPhase.ACTIVE -> context.getString(R.string.route_simulating)
        !LocationFeed.enabled(context) -> context.getString(R.string.route_location_off)
        // Never had GPS on this trip: it is being waited for, not lost.
        state.gpsLost && state.progress == null ->
            context.getString(if (fix == null) R.string.route_waiting_gps else R.string.route_approximate)
        state.gpsLost -> context.getString(R.string.route_gps_lost)
        state.error != null -> error(context, state.error!!)
        state.phase == SessionPhase.ROUTING -> context.getString(R.string.route_routing)
        state.phase == SessionPhase.PREVIEW -> state.route?.let {
            context.getString(R.string.route_preview, state.selected + 1, state.routes.size,
                texts.duration(it.durationSec), texts.distance(it.distanceM))
        }
        state.rerouting -> context.getString(R.string.route_rerouting)
        state.progress?.offRoute == true -> context.getString(R.string.route_off_route)
        fix == null -> context.getString(R.string.route_waiting_gps)
        fix.coarse -> context.getString(R.string.route_approximate)
        else -> null
    }
}
