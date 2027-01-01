package dev.autobridge.navigation.route

import android.content.Context
import androidx.core.content.edit
import dev.autobridge.navigation.search.SearchMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [mapEnabled] and [routingEnabled] are the feature flags; both are off until the user turns them
 * on. [endpoint] is empty until the user chooses a server, so no position leaves the phone for a
 * server they have not picked.
 */
data class RouteConfig(
    val mapEnabled: Boolean = false,
    val routingEnabled: Boolean = false,
    val endpoint: String = "",
    val geocoder: String = DEFAULT_GEOCODER,
    val tiles: String = DEFAULT_TILES,
    val glyphs: String = DEFAULT_GLYPHS,
    val avoidTolls: Boolean = false,
    val avoidHighways: Boolean = false,
    val autoReroute: Boolean = true,
    val headingUp: Boolean = true,
    val perspective: Boolean = true,
    val autoZoom: Boolean = true,
    val voice: Boolean = false,
    /** Suggestions while typing, from [PlaceSuggester]. */
    val suggest: Boolean = true,
    val searchMode: SearchMode = SearchMode.HYBRID,
    /** Google's results in the list, without a key, see docs/SEARCH.md. Only the user turns it on. */
    val googleList: Boolean = false,
    val saveRecent: Boolean = false,
    /** A map in Duo Screen's navigation panel. */
    val duoMap: Boolean = false,
    /** A small map over the home screens of the phone and the car while a trip runs. */
    val floatingMap: Boolean = false,
    /** The car home's navigation widget shows a live map under its turn card. */
    val dashboardMap: Boolean = false,
    /** The car home is the map with the Now Playing card beside it, instead of the user's home layout. */
    val mapHome: Boolean = false,
    val routingMode: RoutingMode = RoutingMode.AUTO,
    val profile: RouteProfile = RouteProfile.CAR,
    /** The list of downloadable regions; empty until the user chooses a server, like [endpoint]. */
    val catalogUrl: String = DEFAULT_CATALOG,
    val wifiOnly: Boolean = true,
    /** Draw from a downloaded map where there is one. */
    val offlineMap: Boolean = true,
    /** Go on from the last position while GPS is silent, see [DeadReckoner]. */
    val deadReckoning: Boolean = true,
    val marker: VehicleMarker = VehicleMarker.ARROW,
    /** Asks the server that made the route for its speed limits as well. */
    val speedLimits: Boolean = true,
    /** No + and - on the car's map; pinching still works. */
    val hideZoom: Boolean = false,
    /** The driver sits on the right: cards to the right, map tools to the left. */
    val driverRight: Boolean = false,
    /** The small map grows while a turn is near. */
    val floatingGrows: Boolean = true,
    val voiceLanguage: VoiceLanguage = VoiceLanguage.AUTO,
    /** Percent of the car's or phone's own guidance volume. */
    val voiceVolume: Int = 100,
    val arrivalEnergy: Boolean = true
) {
    /** The other modes keep what they promise: nothing to Google, or Google in its own window. */
    val asksGoogleForList: Boolean get() = googleList && searchMode == SearchMode.HYBRID

    companion object {
        const val DEFAULT_GEOCODER = "https://nominatim.openstreetmap.org"
        const val DEFAULT_TILES = "https://tiles.openfreemap.org/planet"
        /** One release that stays; its catalog.json is replaced when the regions are built anew. */
        const val DEFAULT_CATALOG = "https://github.com/guitar-dev-io/autobridge/releases/download/offline-maps/catalog.json"
        const val DEFAULT_GLYPHS = "https://tiles.openfreemap.org/fonts/{fontstack}/{range}.pbf"

        /** The FOSSGIS public server: for trying out, under its fair-use limits, never a default. */
        const val PUBLIC_DEMO = "https://valhalla1.openstreetmap.de"
    }
}

object RouteSettings {
    private const val PREFS = "autobridge_route"
    private val _config = MutableStateFlow(RouteConfig())
    val config: StateFlow<RouteConfig> = _config.asStateFlow()

    fun current(): RouteConfig = _config.value

    fun restore(context: Context) {
        val p = prefs(context)
        val d = RouteConfig()
        _config.value = RouteConfig(
            mapEnabled = p.getBoolean("map", d.mapEnabled),
            routingEnabled = p.getBoolean("routing", d.routingEnabled),
            endpoint = p.getString("endpoint", null) ?: d.endpoint,
            geocoder = p.getString("geocoder", null) ?: d.geocoder,
            tiles = p.getString("tiles", null) ?: d.tiles,
            glyphs = p.getString("glyphs", null) ?: d.glyphs,
            avoidTolls = p.getBoolean("avoid_tolls", d.avoidTolls),
            avoidHighways = p.getBoolean("avoid_highways", d.avoidHighways),
            autoReroute = p.getBoolean("auto_reroute", d.autoReroute),
            headingUp = p.getBoolean("heading_up", d.headingUp),
            perspective = p.getBoolean("perspective", d.perspective),
            autoZoom = p.getBoolean("auto_zoom", d.autoZoom),
            voice = p.getBoolean("voice", d.voice),
            saveRecent = p.getBoolean("save_recent", d.saveRecent),
            suggest = p.getBoolean("suggest", d.suggest),
            searchMode = SearchMode.entries.firstOrNull { it.name == p.getString("search_mode", null) } ?: d.searchMode,
            googleList = p.getBoolean("google_list", d.googleList),
            duoMap = p.getBoolean("duo_map", d.duoMap),
            floatingMap = p.getBoolean("floating_map", d.floatingMap),
            dashboardMap = p.getBoolean("dashboard_map", d.dashboardMap),
            mapHome = p.getBoolean("map_home", d.mapHome),
            routingMode = RoutingMode.entries.firstOrNull { it.name == p.getString("routing_mode", null) } ?: d.routingMode,
            profile = RouteProfile.entries.firstOrNull { it.name == p.getString("profile", null) } ?: d.profile,
            // Empty was what "not set" looked like before there was a default.
            catalogUrl = p.getString("offline_catalog", null)?.ifEmpty { null } ?: d.catalogUrl,
            wifiOnly = p.getBoolean("offline_wifi_only", d.wifiOnly),
            offlineMap = p.getBoolean("offline_map", d.offlineMap),
            deadReckoning = p.getBoolean("dead_reckoning", d.deadReckoning),
            marker = VehicleMarker.entries.firstOrNull { it.name == p.getString("marker", null) } ?: d.marker,
            speedLimits = p.getBoolean("speed_limits", d.speedLimits),
            hideZoom = p.getBoolean("hide_zoom", d.hideZoom),
            driverRight = p.getBoolean("driver_right", d.driverRight),
            floatingGrows = p.getBoolean("floating_grows", d.floatingGrows),
            voiceLanguage = VoiceLanguage.entries.firstOrNull { it.name == p.getString("voice_language", null) } ?: d.voiceLanguage,
            voiceVolume = p.getInt("voice_volume", d.voiceVolume).coerceIn(10, 100),
            arrivalEnergy = p.getBoolean("arrival_energy", d.arrivalEnergy)
        )
    }

    fun update(context: Context, transform: (RouteConfig) -> RouteConfig) {
        val next = transform(_config.value)
        if (next == _config.value) return
        prefs(context).edit {
            putBoolean("map", next.mapEnabled)
            putBoolean("routing", next.routingEnabled)
            putString("endpoint", next.endpoint)
            putString("geocoder", next.geocoder)
            putString("tiles", next.tiles)
            putString("glyphs", next.glyphs)
            putBoolean("avoid_tolls", next.avoidTolls)
            putBoolean("avoid_highways", next.avoidHighways)
            putBoolean("auto_reroute", next.autoReroute)
            putBoolean("heading_up", next.headingUp)
            putBoolean("perspective", next.perspective)
            putBoolean("auto_zoom", next.autoZoom)
            putBoolean("voice", next.voice)
            putBoolean("save_recent", next.saveRecent)
            putBoolean("suggest", next.suggest)
            putString("search_mode", next.searchMode.name)
            putBoolean("google_list", next.googleList)
            putBoolean("duo_map", next.duoMap)
            putBoolean("floating_map", next.floatingMap)
            putBoolean("dashboard_map", next.dashboardMap)
            putBoolean("map_home", next.mapHome)
            putString("routing_mode", next.routingMode.name)
            putString("profile", next.profile.name)
            putString("offline_catalog", next.catalogUrl)
            putBoolean("offline_wifi_only", next.wifiOnly)
            putBoolean("offline_map", next.offlineMap)
            putBoolean("dead_reckoning", next.deadReckoning)
            putString("marker", next.marker.name)
            putBoolean("speed_limits", next.speedLimits)
            putBoolean("hide_zoom", next.hideZoom)
            putBoolean("driver_right", next.driverRight)
            putBoolean("floating_grows", next.floatingGrows)
            putString("voice_language", next.voiceLanguage.name)
            putInt("voice_volume", next.voiceVolume)
            putBoolean("arrival_energy", next.arrivalEnergy)
        }
        _config.value = next
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
