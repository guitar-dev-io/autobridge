package dev.autobridge.navigation.route

import dev.autobridge.design.ThemePalette
import org.json.JSONArray
import org.json.JSONObject

/**
 * A MapLibre style for OpenMapTiles vector tiles, coloured entirely from the app's theme, so the
 * map follows every preset and day/night without a second theme engine.
 */
object MapStyle {
    const val ROUTE_SOURCE = "ab-route"
    const val ALTERNATE_SOURCE = "ab-alternates"
    const val DONE_SOURCE = "ab-done"
    const val MARKER_SOURCE = "ab-markers"
    /** The vehicle alone, since it moves far more often than anything else. */
    const val VEHICLE_SOURCE = "ab-position"
    const val ATTRIBUTION = "© OpenMapTiles © OpenStreetMap contributors · OpenFreeMap"

    /** [buildings3d] raises buildings by the heights the tiles carry; otherwise they are flat footprints. */
    fun build(palette: ThemePalette, tilesUrl: String, glyphsUrl: String, buildings3d: Boolean = false): String {
        val land = palette.background
        val ground = mix(palette.background, palette.cardFill, 0.9f)
        val green = mix(palette.background, palette.good, 0.16f)
        val water = mix(palette.background, palette.accent, 0.22f)
        val minor = mix(palette.background, palette.textSecondary, 0.46f)
        val major = mix(palette.background, palette.textSecondary, 0.70f)
        val highway = mix(palette.textSecondary, palette.accent, 0.35f)

        val layers = JSONArray()
        layers.put(JSONObject().put("id", "background").put("type", "background")
            .put("paint", JSONObject().put("background-color", css(land))))
        layers.put(fill("park", "landcover", ground))
        layers.put(fill("park-area", "park", green))
        layers.put(fill("landuse", "landuse", ground))
        layers.put(fill("water", "water", water))
        layers.put(road("road-minor", listOf("minor", "service", "track"), minor, 0.8, 8.0))
        layers.put(road("road-main", listOf("tertiary", "secondary", "primary", "trunk"), major, 1.2, 12.0))
        layers.put(road("road-highway", listOf("motorway"), highway, 1.6, 15.0))
        // Under the route, so a tall block never hides the way.
        layers.put(buildings(mix(palette.background, palette.textSecondary, 0.22f), buildings3d))

        layers.put(line("route-alternate", ALTERNATE_SOURCE, mix(palette.background, palette.accent, 0.45f), 5.0))
        layers.put(line("route-done", DONE_SOURCE, mix(palette.background, palette.textSecondary, 0.6f), 8.0))
        // A soft glow round the way ahead, then its edge, then the line itself.
        layers.put(line("route-glow", ROUTE_SOURCE, palette.accent, 22.0).also {
            it.getJSONObject("paint").put("line-opacity", 0.35).put("line-blur", 8)
        })
        layers.put(line("route-casing", ROUTE_SOURCE, mix(palette.accent, palette.text, 0.55f), 12.0))
        layers.put(line("route", ROUTE_SOURCE, palette.accent, 8.0))

        layers.put(label("road-label", "transportation_name", 14.0, palette.text, land, "line", 13.0))
        // Parks carry their own names, written in the green they are drawn with.
        layers.put(label("park-label", "park", 12.0, mix(palette.good, palette.text, 0.35f), land, "point", 13.0))
        layers.put(label("place-label", "place", 14.0, palette.text, land, "point", 3.0))

        layers.put(JSONObject().put("id", "markers").put("type", "circle").put("source", MARKER_SOURCE)
            .put("paint", JSONObject()
                .put("circle-radius", 8)
                .put("circle-color", JSONArray().put("match").put(JSONArray().put("get").put("kind"))
                    .put("destination").put(css(palette.danger)).put("stop").put(css(palette.warn))
                    .put("start").put(css(palette.good)).put(css(palette.accent)))
                .put("circle-stroke-width", 3)
                .put("circle-stroke-color", css(palette.text))))

        layers.put(JSONObject().put("id", "position").put("type", "circle").put("source", VEHICLE_SOURCE)
            .put("paint", JSONObject().put("circle-radius", 8).put("circle-color", css(palette.accent))
                .put("circle-stroke-width", 3).put("circle-stroke-color", css(palette.text))
                // Paler where the position is only reckoned.
                .put("circle-opacity", JSONArray().put("case").put(JSONArray().put("to-boolean").put(JSONArray().put("get").put("estimated"))).put(0.45).put(1))))

        val empty = JSONObject().put("type", "geojson")
            .put("data", JSONObject().put("type", "FeatureCollection").put("features", JSONArray()))
        val sources = JSONObject()
            .put("openmaptiles", JSONObject().put("type", "vector").put("url", tilesUrl).put("attribution", ATTRIBUTION))
        listOf(ROUTE_SOURCE, ALTERNATE_SOURCE, DONE_SOURCE, MARKER_SOURCE, VEHICLE_SOURCE).forEach { sources.put(it, JSONObject(empty.toString())) }

        return JSONObject().put("version", 8).put("glyphs", glyphsUrl).put("sources", sources).put("layers", layers).toString()
    }

    private fun fill(id: String, sourceLayer: String, color: Int) = JSONObject()
        .put("id", id).put("type", "fill").put("source", "openmaptiles").put("source-layer", sourceLayer)
        .put("paint", JSONObject().put("fill-color", css(color)))

    private fun buildings(color: Int, raised: Boolean): JSONObject {
        val layer = JSONObject().put("id", "buildings").put("source", "openmaptiles").put("source-layer", "building")
        if (!raised) return layer.put("type", "fill").put("minzoom", 15)
            .put("paint", JSONObject().put("fill-color", css(color)).put("fill-opacity", 0.6))
        fun property(name: String) = JSONArray().put("coalesce").put(JSONArray().put("get").put(name)).put(0)
        return layer.put("type", "fill-extrusion").put("minzoom", 14.5)
            .put("filter", JSONArray().put("!=").put(JSONArray().put("get").put("hide_3d")).put(true))
            .put("paint", JSONObject().put("fill-extrusion-color", css(color)).put("fill-extrusion-opacity", 0.8)
                .put("fill-extrusion-height", property("render_height"))
                .put("fill-extrusion-base", property("render_min_height")))
    }

    private fun zoomWidth(near: Double, far: Double) = JSONArray().put("interpolate")
        .put(JSONArray().put("exponential").put(1.4)).put(JSONArray().put("zoom"))
        .put(10).put(near).put(18).put(far)

    private fun road(id: String, classes: List<String>, color: Int, near: Double, far: Double) = JSONObject()
        .put("id", id).put("type", "line").put("source", "openmaptiles").put("source-layer", "transportation")
        .put("filter", JSONArray().put("in").put(JSONArray().put("get").put("class"))
            .put(JSONArray().put("literal").put(JSONArray(classes))))
        .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
        .put("paint", JSONObject().put("line-color", css(color)).put("line-width", zoomWidth(near, far)))

    private fun line(id: String, source: String, color: Int, width: Double) = JSONObject()
        .put("id", id).put("type", "line").put("source", source)
        .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
        .put("paint", JSONObject().put("line-color", css(color)).put("line-width", width))

    private fun label(id: String, sourceLayer: String, size: Double, color: Int, halo: Int, placement: String, minZoom: Double) =
        JSONObject().put("id", id).put("type", "symbol").put("source", "openmaptiles").put("source-layer", sourceLayer)
            .put("minzoom", minZoom)
            .put("layout", JSONObject()
                .put("text-field", JSONArray().put("coalesce").put(JSONArray().put("get").put("name:latin"))
                    .put(JSONArray().put("get").put("name")))
                .put("text-font", JSONArray().put("Noto Sans Regular"))
                .put("text-size", size).put("symbol-placement", placement))
            .put("paint", JSONObject().put("text-color", css(color)).put("text-halo-color", css(halo)).put("text-halo-width", 1.5))

    /** [a] blended toward [b] by [amount], opaque. */
    fun mix(a: Int, b: Int, amount: Float): Int {
        fun channel(shift: Int): Int {
            val from = a shr shift and 0xFF
            val to = b shr shift and 0xFF
            return (from + (to - from) * amount).toInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    private fun css(color: Int) = "#%06x".format(color and 0xFFFFFF)
}
