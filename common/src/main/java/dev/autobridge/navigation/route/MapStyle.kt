package dev.autobridge.navigation.route

import dev.autobridge.design.ThemePalette
import org.json.JSONArray
import org.json.JSONObject

/** The places a driver stops for, by the OpenStreetMap kind the map tiles carry. */
enum class MapPlace(val subclass: String) {
    FUEL("fuel"), CHARGING("charging_station"), TOILETS("toilets"), PARKING("parking");

    companion object {
        /** On the way, what one stops for; parking is noise until the destination is near. */
        fun wanted(state: SessionState, speedMps: Float = 0f): Set<MapPlace> {
            val left = state.progress?.remainingM?.takeIf { state.guiding } ?: return entries.toSet()
            // At speed the map shows a wide area; there the fuel stations, which have toilets, are enough.
            val stops = if (speedMps > FAST_MPS) entries.toSet() - TOILETS else entries.toSet()
            return if (left > PARKING_M) stops - PARKING else stops
        }

        private const val FAST_MPS = 20f

        private const val PARKING_M = 2_000.0
    }
}

/**
 * A MapLibre style for OpenMapTiles vector tiles, coloured entirely from the app's theme, so the
 * map follows every preset and day/night without a second theme engine.
 */
object MapStyle {
    const val TILES = "openmaptiles"
    const val PLACES_LAYER = "places"
    const val FUEL_LAYER = "fuel-places"
    const val ROUTE_SOURCE = "ab-route"
    const val ALTERNATE_SOURCE = "ab-alternates"
    const val DONE_SOURCE = "ab-done"
    /** The stretch the vehicle is on, apart from the rest: only this changes as it moves. */
    const val NEAR_SOURCE = "ab-route-near"
    const val DONE_NEAR_SOURCE = "ab-done-near"
    const val MARKER_SOURCE = "ab-markers"
    const val ARROW = "ab-arrow"
    const val PLACE_PREFIX = "ab-place-"
    /** The pictures of the pins: destination, stop, start and [PIN_RESULT]; the drawer supplies them. */
    const val PIN_PREFIX = "ab-pin-"
    const val PIN_RESULT = PIN_PREFIX + "result"
    private const val WHITE = 0xFFFFFFFF.toInt()

    /** The vehicle alone, since it moves far more often than anything else. */
    const val VEHICLE_SOURCE = "ab-position"
    const val ATTRIBUTION = "© OpenMapTiles © OpenStreetMap contributors · OpenFreeMap"

    /** [buildings3d] raises buildings by the heights the tiles carry; otherwise they are flat footprints. */
    fun build(
        palette: ThemePalette, tilesUrl: String, glyphsUrl: String, buildings3d: Boolean = false,
        /** The vehicle as an arrow where its heading is known; the drawer supplies [ARROW]. */
        arrow: Boolean = false,
        /** The vehicle is a small car and not an arrow. */
        standing: Boolean = false,
        /** Places worth a stop, by [MapPlace]; the drawer supplies their pictures. */
        places: Set<MapPlace> = emptySet(),
        /** How much larger than usual the place pictures are drawn; their names follow. */
        placeScale: Float = 1f
    ): String {
        // By day the land is tinted and the roads are white with an edge, as on a paper map: grey
        // lines on white all looked alike. At night light roads on dark land already stand out.
        val light = palette.isLight
        val land = if (light) mix(palette.background, palette.textSecondary, 0.15f) else palette.background
        val ground = if (light) mix(palette.background, palette.textSecondary, 0.12f) else mix(palette.background, palette.cardFill, 0.9f)
        val green = mix(land, palette.good, if (light) 0.22f else 0.16f)
        val water = mix(land, palette.accent, if (light) 0.34f else 0.22f)
        val minor = if (light) palette.background else mix(palette.background, palette.textSecondary, 0.46f)
        val major = if (light) palette.background else mix(palette.background, palette.textSecondary, 0.70f)
        val highway = if (light) mix(palette.background, palette.warn, 0.45f) else mix(palette.background, palette.textSecondary, 0.80f)
        val halo = if (light) palette.background else land

        val layers = JSONArray()
        layers.put(JSONObject().put("id", "background").put("type", "background")
            .put("paint", JSONObject().put("background-color", css(land))))
        layers.put(fill("park", "landcover", ground))
        layers.put(fill("park-area", "park", green))
        layers.put(fill("landuse", "landuse", ground))
        layers.put(fill("water", "water", water))
        val roads = listOf(
            Road("road-minor", listOf("minor", "service", "track"), minor, 0.8, if (light) 9.0 else 8.0, 0.30f),
            Road("road-main", listOf("tertiary", "secondary", "primary", "trunk"), major, if (light) 2.0 else 1.2, if (light) 16.0 else 12.0, 0.62f),
            Road("road-highway", listOf("motorway"), highway, if (light) 2.6 else 1.6, if (light) 18.0 else 15.0, 0f)
        )
        // Every edge first, so that roads which meet run into each other.
        if (light) roads.forEach {
            val edge = if (it.edge == 0f) mix(palette.warn, palette.textSecondary, 0.35f) else mix(land, palette.textSecondary, it.edge)
            layers.put(road("${it.id}-edge", it.classes, edge, it.near + 1.0, it.far + 3.0))
        }
        roads.forEach { layers.put(road(it.id, it.classes, it.color, it.near, it.far)) }
        // Under the route, so a tall block never hides the way.
        layers.put(buildings(if (light) mix(land, palette.textSecondary, 0.10f) else mix(palette.background, palette.textSecondary, 0.22f), buildings3d))

        layers.put(line("route-alternate", ALTERNATE_SOURCE, if (light) mix(palette.textSecondary, palette.accent, 0.3f) else mix(palette.background, palette.accent, 0.45f), 3.5, 9.0))
        for ((suffix, source) in listOf("" to DONE_SOURCE, "-near" to DONE_NEAR_SOURCE)) {
            layers.put(line("route-done$suffix", source, mix(palette.background, palette.textSecondary, 0.6f), 5.0, 14.0))
        }
        val ahead = listOf("" to ROUTE_SOURCE, "-near" to NEAR_SOURCE)
        // A soft glow round the way ahead, then its edge, then the line itself.
        for ((suffix, source) in ahead) layers.put(line("route-glow$suffix", source, palette.accent, 14.0, 34.0).also {
            it.getJSONObject("paint").put("line-opacity", 0.35).put("line-blur", 8)
        })
        for ((suffix, source) in ahead) layers.put(line("route-casing$suffix", source, mix(palette.accent, palette.text, 0.55f), 11.0, 20.0))
        for ((suffix, source) in ahead) layers.put(line("route$suffix", source, palette.accent, 7.5, 14.0))

        // Before the road names: what is later in the list is placed first, so a station's name gives way to them all.
        if (MapPlace.FUEL in places) layers.put(fuelLabel(palette.text, halo, placeScale))
        // Side streets are named only close up; from further out their names hid the main roads'.
        layers.put(label("road-label", "transportation_name", 16.0, palette.text, halo, "line", 13.0)
            .put("filter", among("class", MAIN_ROADS)))
        layers.put(label("street-label", "transportation_name", 14.0, palette.text, halo, "line", 15.5)
            .put("filter", JSONArray().put("!").put(among("class", MAIN_ROADS))))
        // Parks carry their own names, written in the green they are drawn with.
        layers.put(label("park-label", "park", 12.0, mix(palette.good, palette.text, 0.35f), halo, "point", 14.0))
        layers.put(label("place-label", "place", 16.0, palette.text, halo, "point", 3.0)
            .put("filter", among("class", TOWNS)))
        layers.put(label("place-small-label", "place", 13.0, palette.textSecondary, halo, "point", 14.5)
            .put("filter", JSONArray().put("!").put(among("class", TOWNS))))

        if (places.isNotEmpty()) layers.put(places(places))
        // After the other places, so that they give way to it.
        if (MapPlace.FUEL in places) layers.put(fuelPlaces())

        // Pins standing on their point; where a trip starts is a ring round it, since nobody goes there.
        val markers = JSONObject().put("id", "markers").put("type", "symbol").put("source", MARKER_SOURCE)
            .put("layout", JSONObject()
                .put("icon-image", JSONArray().put("concat").put(PIN_PREFIX).put(get("kind")))
                .put("icon-anchor", JSONArray().put("match").put(get("kind")).put("start").put("center").put("bottom"))
                .put("icon-allow-overlap", true).put("icon-ignore-placement", true))
        layers.put(markers)

        // Paler where the position is only reckoned.
        fun shade(pale: Double) = JSONArray().put("case").put(JSONArray().put("to-boolean").put(get("estimated"))).put(pale).put(1)
        val dot = JSONObject().put("id", "position").put("type", "circle").put("source", VEHICLE_SOURCE)
            .put("paint", JSONObject().put("circle-radius", 8).put("circle-color", css(palette.accent))
                .put("circle-stroke-width", 3).put("circle-stroke-color", css(WHITE)).put("circle-opacity", shade(0.45)))
        // A soft ring of its own colour, so that a small dot is found at once on a pale map.
        val glow = JSONObject().put("id", "position-glow").put("type", "circle").put("source", VEHICLE_SOURCE)
            .put("paint", JSONObject().put("circle-radius", 22).put("circle-color", css(palette.accent)).put("circle-opacity", 0.2))
        layers.put(glow)
        layers.put(dot)
        if (arrow) {
            val headed = JSONArray().put("has").put("bearing")
            dot.put("filter", JSONArray().put("!").put(headed))
            glow.put("filter", JSONArray().put("!").put(headed))
            layers.put(JSONObject().put("id", "vehicle").put("type", "symbol").put("source", VEHICLE_SOURCE)
                .put("filter", headed)
                .put("layout", JSONObject().put("icon-image", ARROW).put("icon-rotate", get(if (standing) "turn" else "bearing"))
                    // A car lying flat on a tilted map is too short to be told from another. Upright, the map
                    // would turn it by an angle taken from its own slanted grid; see MapCamera.onScreen.
                    .put("icon-pitch-alignment", if (standing) "viewport" else "map")
                    .put("icon-rotation-alignment", if (standing) "viewport" else "map").put("icon-allow-overlap", true).put("icon-ignore-placement", true))
                .put("paint", JSONObject().put("icon-opacity", shade(0.55))))
        }

        val empty = JSONObject().put("type", "geojson")
            .put("data", JSONObject().put("type", "FeatureCollection").put("features", JSONArray()))
        val sources = JSONObject()
            .put(TILES, JSONObject().put("type", "vector").put("url", tilesUrl).put("attribution", ATTRIBUTION))
        listOf(ROUTE_SOURCE, NEAR_SOURCE, ALTERNATE_SOURCE, DONE_SOURCE, DONE_NEAR_SOURCE, MARKER_SOURCE, VEHICLE_SOURCE).forEach { sources.put(it, JSONObject(empty.toString())) }

        return JSONObject().put("version", 8).put("glyphs", glyphsUrl).put("sources", sources).put("layers", layers).toString()
    }

    private class Road(val id: String, val classes: List<String>, val color: Int, val near: Double, val far: Double, val edge: Float)

    private val MAIN_ROADS = listOf("motorway", "trunk", "primary", "secondary", "tertiary")
    /**
     * The brands and how OpenStreetMap writes them, in lower case. The first that matches wins: PTT's
     * Thai spelling "พีทีที" holds PT's "พีที".
     */
    private val FUEL_BRANDS = listOf(
        "ปตท." to listOf("ปตท", "ป.ต.ท", "ptt", "p t t", "พีทีที"),
        "บางจาก" to listOf("บางจาก", "bangchak"),
        "Shell" to listOf("shell", "เชลล์"),
        "Caltex" to listOf("caltex", "คาลเท็กซ์", "คาลเท็ก"),
        "Esso" to listOf(" esso", "เอสโซ"),
        "Susco" to listOf("susco", "ซัสโก้"),
        // Two letters alone are in too many words.
        "PT" to listOf(" pt ", "ปั๊มpt", "ปั้มpt", "น้ำมันpt", "พีที")
    )
    private const val FUEL_TEXT = 12.5f
    /** Half the height of a place's picture at its usual size. */
    private const val PLACE_HALF_DP = 14
    private val TOWNS = listOf("continent", "country", "state", "province", "city", "town", "suburb", "village", "island")

    private fun among(name: String, values: List<String>) =
        JSONArray().put("in").put(get(name)).put(JSONArray().put("literal").put(JSONArray(values)))

    private fun get(name: String) = JSONArray().put("get").put(name)

    /** Every place but the fuel stations, which have a layer of their own. */
    private fun places(wanted: Set<MapPlace>) = JSONObject()
        .put("id", PLACES_LAYER).put("type", "symbol").put("source", TILES).put("source-layer", "poi").put("minzoom", 13)
        .put("filter", JSONArray().put("in").put(get("subclass"))
            .put(JSONArray().put("literal").put(JSONArray((wanted - MapPlace.FUEL).map { it.subclass }))))
        .put("layout", JSONObject().put("icon-image", JSONArray().put("concat").put(PLACE_PREFIX).put(get("subclass")))

            // Further apart in a wide view, which would otherwise be covered with them.
            .put("icon-padding", JSONArray().put("interpolate").put(JSONArray().put("linear")).put(JSONArray().put("zoom"))
                .put(14).put(60).put(15).put(36).put(16).put(12)))

    /**
     * Fuel stations are never left out: a name is placed on its own, and would be left pointing at
     * nothing. Other places and names give way to them. No padding, so that a station's own name fits
     * right under its picture.
     */
    private fun fuelPlaces() = JSONObject()
        .put("id", FUEL_LAYER).put("type", "symbol").put("source", TILES).put("source-layer", "poi").put("minzoom", 13)
        .put("filter", JSONArray().put("==").put(get("subclass")).put(MapPlace.FUEL.subclass))
        .put("layout", JSONObject().put("icon-image", JSONArray().put("concat").put(PLACE_PREFIX).put(get("subclass")))
            .put("icon-allow-overlap", true).put("icon-padding", 0))

    /** The brand where the station's name tells it, otherwise the name itself, under the picture. */
    private fun fuelLabel(color: Int, halo: Int, scale: Float): JSONObject {
        val size = FUEL_TEXT * scale
        return JSONObject().put("id", "fuel-label").put("type", "symbol").put("source", TILES).put("source-layer", "poi")
            .put("minzoom", 14.5)
            .put("filter", JSONArray().put("all")
                .put(JSONArray().put("==").put(get("subclass")).put(MapPlace.FUEL.subclass))
                .put(JSONArray().put("any").put(JSONArray().put("has").put("name:th")).put(JSONArray().put("has").put("name"))))
            .put("layout", JSONObject()
                .put("text-field", fuelName())
                .put("text-font", JSONArray().put("Noto Sans Regular"))
                .put("text-size", size.toDouble())
                .put("text-anchor", "top")
                // Clear of the picture: half its height and the text's own padding, in ems.
                .put("text-offset", JSONArray().put(0).put(((PLACE_HALF_DP * scale + 3) / size).toDouble()))
                // A long name wraps, at its spaces only: Thai words stay whole. Not cut short in the
                // expression: the native map counts bytes there, and half a Thai letter spoils the tile.
                .put("text-max-width", 9))
            .put("paint", JSONObject().put("text-color", css(color)).put("text-halo-color", css(halo)).put("text-halo-width", 2))
    }

    /** The station's own names decide the brand; the English one, often a mistake, only where they name none. */
    private fun fuelName(): JSONArray {
        val brand = JSONArray().put("case")
        listOf(listOf("name", "name:th"), listOf("name:en")).forEach { keys ->
            // Spaced so that a short brand can be matched as a whole word.
            val joined = JSONArray().put("concat").put(" ")
            keys.forEach { joined.put(get(it)).put(" ") }
            val names = JSONArray().put("downcase").put(joined)
            FUEL_BRANDS.forEach { (label, spellings) ->
                val any = JSONArray().put("any")
                spellings.forEach { any.put(JSONArray().put("in").put(it).put(names)) }
                brand.put(any).put(label)
            }
        }
        return brand.put(JSONArray().put("coalesce").put(get("name:th")).put(get("name")))
    }

    private fun fill(id: String, sourceLayer: String, color: Int) = JSONObject()
        .put("id", id).put("type", "fill").put("source", TILES).put("source-layer", sourceLayer)
        .put("paint", JSONObject().put("fill-color", css(color)))

    private fun buildings(color: Int, raised: Boolean): JSONObject {
        val layer = JSONObject().put("id", "buildings").put("source", TILES).put("source-layer", "building")
        if (!raised) return layer.put("type", "fill").put("minzoom", 15)
            .put("paint", JSONObject().put("fill-color", css(color)).put("fill-opacity", 0.6))
        fun property(name: String) = JSONArray().put("coalesce").put(JSONArray().put("get").put(name)).put(0)
        return layer.put("type", "fill-extrusion").put("minzoom", 15)
            .put("filter", JSONArray().put("!=").put(JSONArray().put("get").put("hide_3d")).put(true))
            .put("paint", JSONObject().put("fill-extrusion-color", css(color)).put("fill-extrusion-opacity", 0.7)
                .put("fill-extrusion-height", property("render_height"))
                .put("fill-extrusion-base", property("render_min_height")))
    }

    private fun zoomWidth(near: Double, far: Double) = JSONArray().put("interpolate")
        .put(JSONArray().put("exponential").put(1.4)).put(JSONArray().put("zoom"))
        .put(10).put(near).put(18).put(far)

    private fun road(id: String, classes: List<String>, color: Int, near: Double, far: Double) = JSONObject()
        .put("id", id).put("type", "line").put("source", TILES).put("source-layer", "transportation")
        .put("filter", JSONArray().put("in").put(JSONArray().put("get").put("class"))
            .put(JSONArray().put("literal").put(JSONArray(classes))))
        .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
        .put("paint", JSONObject().put("line-color", css(color)).put("line-width", zoomWidth(near, far)))

    private fun line(id: String, source: String, color: Int, near: Double, far: Double) = JSONObject()
        .put("id", id).put("type", "line").put("source", source)
        .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
        .put("paint", JSONObject().put("line-color", css(color)).put("line-width", zoomWidth(near, far)))

    private fun label(id: String, sourceLayer: String, size: Double, color: Int, halo: Int, placement: String, minZoom: Double) =
        JSONObject().put("id", id).put("type", "symbol").put("source", TILES).put("source-layer", sourceLayer)
            .put("minzoom", minZoom)
            .put("layout", JSONObject()
                .put("text-field", JSONArray().put("coalesce").put(JSONArray().put("get").put("name:latin"))
                    .put(JSONArray().put("get").put("name")))
                .put("text-font", JSONArray().put("Noto Sans Regular"))
                .put("text-size", size).put("symbol-placement", placement))
            .put("paint", JSONObject().put("text-color", css(color)).put("text-halo-color", css(halo)).put("text-halo-width", 2))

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
