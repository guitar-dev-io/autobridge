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
    const val ATTRIBUTION = "© OpenMapTiles © OpenStreetMap contributors · OpenFreeMap"

    fun build(palette: ThemePalette, tilesUrl: String, glyphsUrl: String): String {
        val land = palette.background
        val ground = mix(palette.background, palette.cardFill, 0.6f)
        val water = mix(palette.background, palette.accent, 0.22f)
        val minor = mix(palette.background, palette.textSecondary, 0.28f)
        val major = mix(palette.background, palette.textSecondary, 0.48f)
        val highway = mix(palette.textSecondary, palette.accent, 0.35f)

        val layers = JSONArray()
        layers.put(JSONObject().put("id", "background").put("type", "background")
            .put("paint", JSONObject().put("background-color", css(land))))
        layers.put(fill("park", "landcover", ground))
        layers.put(fill("landuse", "landuse", ground))
        layers.put(fill("water", "water", water))
        layers.put(road("road-minor", listOf("minor", "service", "track"), minor, 0.6, 7.0))
        layers.put(road("road-main", listOf("tertiary", "secondary", "primary", "trunk"), major, 1.2, 12.0))
        layers.put(road("road-highway", listOf("motorway"), highway, 1.6, 15.0))

        layers.put(line("route-alternate", ALTERNATE_SOURCE, mix(palette.background, palette.accent, 0.45f), 5.0))
        layers.put(line("route-done", DONE_SOURCE, mix(palette.background, palette.textSecondary, 0.6f), 8.0))
        layers.put(line("route-casing", ROUTE_SOURCE, palette.onAccent, 11.0))
        layers.put(line("route", ROUTE_SOURCE, palette.accent, 8.0))

        layers.put(label("road-label", "transportation_name", 12.0, palette.textSecondary, land, "line", 13.0))
        layers.put(label("place-label", "place", 14.0, palette.text, land, "point", 3.0))

        layers.put(JSONObject().put("id", "markers").put("type", "circle").put("source", MARKER_SOURCE)
            .put("paint", JSONObject()
                .put("circle-radius", 8)
                .put("circle-color", JSONArray().put("match").put(JSONArray().put("get").put("kind"))
                    .put("destination").put(css(palette.danger)).put("stop").put(css(palette.warn))
                    .put("start").put(css(palette.good)).put(css(palette.accent)))
                .put("circle-stroke-width", 3)
                .put("circle-stroke-color", css(palette.text))))

        val empty = JSONObject().put("type", "geojson")
            .put("data", JSONObject().put("type", "FeatureCollection").put("features", JSONArray()))
        val sources = JSONObject()
            .put("openmaptiles", JSONObject().put("type", "vector").put("url", tilesUrl).put("attribution", ATTRIBUTION))
        listOf(ROUTE_SOURCE, ALTERNATE_SOURCE, DONE_SOURCE, MARKER_SOURCE).forEach { sources.put(it, JSONObject(empty.toString())) }

        return JSONObject().put("version", 8).put("glyphs", glyphsUrl).put("sources", sources).put("layers", layers).toString()
    }

    private fun fill(id: String, sourceLayer: String, color: Int) = JSONObject()
        .put("id", id).put("type", "fill").put("source", "openmaptiles").put("source-layer", sourceLayer)
        .put("paint", JSONObject().put("fill-color", css(color)))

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
