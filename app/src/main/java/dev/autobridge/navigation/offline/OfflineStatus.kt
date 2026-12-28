package dev.autobridge.navigation.offline

import android.content.Context
import dev.autobridge.BuildConfig
import dev.autobridge.R
import dev.autobridge.navigation.route.Coverage
import dev.autobridge.navigation.route.GeoPoint
import dev.autobridge.navigation.route.Route
import dev.autobridge.navigation.route.RouteSettings
import dev.autobridge.navigation.route.RouteSource
import dev.autobridge.navigation.route.RoutingMode

/** The one or two words that say where routes come from, the same on every screen. */
object OfflineStatus {
    /** For the place shown: is there road data here, and is anything happening to it. */
    fun here(context: Context, point: GeoPoint?): String {
        val state = OfflineRegions.state.value
        val work = state.busy?.second
        val covered = point != null && OfflineRegions.coverage(point) != Coverage.NONE
        return when {
            work is PackageWork.Running -> context.getString(R.string.offline_status_downloading, work.percent)
            work is PackageWork.Installing -> context.getString(R.string.offline_installing)
            RouteSettings.current().routingMode == RoutingMode.ONLINE_ONLY -> context.getString(R.string.offline_status_online)
            covered && state.updates.isNotEmpty() -> context.getString(R.string.offline_status_update)
            covered -> context.getString(R.string.offline_status_ready)
            // Where the phone is comes a moment later.
            point == null && state.installed.any { it.kind == PackageKind.ROUTING } -> context.getString(R.string.route_waiting_gps)
            point != null && state.installed.any { it.kind == PackageKind.ROUTING } || !OfflineRegions.online ->
                context.getString(R.string.offline_status_missing)
            else -> context.getString(R.string.offline_status_online)
        }
    }

    /** Whether [here] says something the user may want to act on or wait for. */
    fun needsAttention(point: GeoPoint?): Boolean {
        val state = OfflineRegions.state.value
        if (state.busy != null) return true
        if (RouteSettings.current().routingMode == RoutingMode.ONLINE_ONLY || point == null) return false
        return if (OfflineRegions.coverage(point) != Coverage.NONE) state.updates.isNotEmpty()
        else state.installed.any { it.kind == PackageKind.ROUTING } || !OfflineRegions.online
    }

    /** Where [route] came from. Nothing in a build that only has the server. */
    fun source(context: Context, route: Route): String? = when {
        !BuildConfig.OFFLINE_ROUTING -> null
        route.source == RouteSource.OFFLINE && route.fallback -> context.getString(R.string.offline_source_offline_fallback)
        route.source == RouteSource.OFFLINE -> context.getString(R.string.offline_source_offline)
        route.fallback -> context.getString(R.string.offline_source_online_fallback)
        else -> context.getString(R.string.offline_status_online)
    }
}
