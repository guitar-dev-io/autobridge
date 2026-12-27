package dev.autobridge.navigation.route

import dev.autobridge.navigation.offline.InstalledMap
import dev.autobridge.navigation.offline.OfflineRegions

/** Where the map's tiles and letters come from at one place: a downloaded map, or the tile server. */
internal data class MapSource(val tiles: String, val glyphs: String, private val local: InstalledMap? = null) {
    /** Kept while it still reaches [point], so a border is crossed once and not back and forth. */
    fun at(point: GeoPoint): MapSource =
        if (local != null && point in local.bounds && OfflineRegions.mapFor(point) != null) this else of(point)

    companion object {
        fun of(point: GeoPoint): MapSource {
            val config = RouteSettings.current()
            val map = OfflineRegions.mapFor(point) ?: return MapSource(config.tiles, config.glyphs)
            return MapSource("pmtiles://file://${map.tiles.path}", "file://${map.fonts.path}/{fontstack}/{range}.pbf", map)
        }
    }
}
