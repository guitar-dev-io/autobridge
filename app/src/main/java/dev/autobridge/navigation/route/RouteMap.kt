package dev.autobridge.navigation.route

import android.content.Context
import android.util.Log
import dev.autobridge.design.ThemePalette
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.sources.GeoJsonSource

/**
 * One MapLibre view that shows the session: route, driven part, alternatives, markers and the
 * vehicle, and follows the vehicle until the user moves the map. Main thread only.
 */
class RouteMap(private val context: Context) {
    val view: MapView
    private var map: MapLibreMap? = null
    private var style: Style? = null
    private var styleKey: String? = null
    private var palette: ThemePalette? = null
    private val shown = HashMap<String, String>()
    private var framed: Any? = null
    private var session = SessionState()
    private var fix: LocationFix? = null
    private var destroyed = false

    /** Off while the user is looking around; [recenter] turns it back on. */
    var following = true
        private set

    private var zoomOffset = 0.0

    /** Pixels of the view covered by cards, which the camera keeps the vehicle out of. */
    private var insetLeft = 0
    private var insetTop = 0

    init {
        MapLibre.getInstance(context.applicationContext)
        // A texture composes with the overlay drawn above it inside a virtual display.
        view = MapView(context, MapLibreMapOptions.createFromAttributes(context)
            .textureMode(true).compassEnabled(false).logoEnabled(false).attributionEnabled(false)
            .camera(CameraPosition.Builder().target(LatLng(13.7563, 100.5018)).zoom(10.0).build()))
        view.onCreate(null)
        view.onStart()
        view.onResume()
        view.setMaximumFps(30)
        view.getMapAsync { ready ->
            if (destroyed) return@getMapAsync
            map = ready
            palette?.let { applyStyle(it) }
        }
    }

    fun applyStyle(next: ThemePalette) {
        palette = next
        val ready = map ?: return
        val config = RouteSettings.current()
        val json = MapStyle.build(next, config.tiles, config.glyphs)
        if (json == styleKey) return
        styleKey = json
        style = null
        shown.clear()
        ready.setStyle(Style.Builder().fromJson(json)) { loaded ->
            if (destroyed) return@setStyle
            style = loaded
            framed = null
            render(session, fix)
        }
    }

    fun setInsets(left: Int, top: Int) {
        if (left == insetLeft && top == insetTop) return
        insetLeft = left
        insetTop = top
        framed = null
        render(session, fix)
    }

    fun render(state: SessionState, position: LocationFix?) {
        session = state
        fix = position
        val loaded = style ?: return
        val route = state.route
        val progress = state.progress.takeIf { state.guiding }

        val ahead: List<GeoPoint>
        val done: List<GeoPoint>
        if (route != null && progress != null && !progress.offRoute) {
            val cut = progress.segment.coerceIn(0, route.points.size - 2)
            done = route.points.subList(0, cut + 1) + progress.position
            ahead = listOf(progress.position) + route.points.subList(cut + 1, route.points.size)
        } else {
            done = emptyList()
            ahead = route?.points.orEmpty()
        }
        set(loaded, MapStyle.ROUTE_SOURCE, lines(listOf(ahead)))
        set(loaded, MapStyle.DONE_SOURCE, lines(listOf(done)))
        set(loaded, MapStyle.ALTERNATE_SOURCE, lines(state.routes.filterIndexed { i, _ -> i != state.selected }.map { it.points }))

        val markers = JSONArray()
        state.destination?.let { markers.put(marker(it.point, "destination")) }
        state.waypoints.forEach { markers.put(marker(it.point, "stop")) }
        if (route != null && state.phase == SessionPhase.PREVIEW) markers.put(marker(route.points.first(), "start"))
        val vehicle = progress?.position ?: position?.point
        vehicle?.let { markers.put(marker(it, "vehicle")) }
        set(loaded, MapStyle.MARKER_SOURCE, collection(markers))
        camera(state, vehicle, position, progress)
    }

    private fun camera(state: SessionState, vehicle: GeoPoint?, position: LocationFix?, progress: RouteProgress?) {
        val ready = map ?: return
        if (state.phase == SessionPhase.PREVIEW) {
            // Frame the choice once, then leave the map to the user.
            val key = state.route ?: return
            if (framed === key || view.width == 0) return
            framed = key
            frame(key)
            return
        }
        framed = null
        if (!following || vehicle == null) return
        val config = RouteSettings.current()
        val speed = position?.speedMps ?: 0f
        val nearTurn = progress != null && progress.distanceToNextM < 200
        val auto = when {
            !config.autoZoom -> 16.0
            nearTurn -> 17.0
            speed > 22 -> 14.0
            speed > 12 -> 15.0
            else -> 16.5
        }
        val heading = progress?.bearingDeg ?: position?.bearingDeg?.takeIf { speed >= 1.5f }
        val camera = CameraPosition.Builder()
            .target(LatLng(vehicle.lat, vehicle.lon))
            .zoom(auto + zoomOffset)
            .tilt(if (config.perspective && state.guiding) 45.0 else 0.0)
        if (!config.headingUp) camera.bearing(0.0) else heading?.let { camera.bearing(it.toDouble()) }
        @Suppress("DEPRECATION")
        ready.setPadding(insetLeft, insetTop + if (config.headingUp) view.height / 4 else 0, 0, 0)
        ready.easeCamera(CameraUpdateFactory.newCameraPosition(camera.build()), EASE_MS)
    }

    private fun frame(route: Route) {
        val ready = map ?: return
        val bounds = LatLngBounds.Builder()
        route.points.forEach { bounds.include(LatLng(it.lat, it.lon)) }
        val pad = view.height / 10
        @Suppress("DEPRECATION")
        ready.setPadding(0, 0, 0, 0)
        runCatching {
            ready.easeCamera(CameraUpdateFactory.newLatLngBounds(bounds.build(), insetLeft + pad, insetTop + pad, pad, pad), EASE_MS)
        }.onFailure { Log.w("AutoBridgeRoute", "cannot frame the route", it) }
    }

    /** The whole route, north up, until [recenter]. */
    fun overview() {
        val route = session.route ?: return
        following = false
        frame(route)
    }

    fun recenter() {
        following = true
        zoomOffset = 0.0
        render(session, fix)
    }

    fun zoomBy(steps: Double) {
        val ready = map ?: return
        if (following) {
            zoomOffset = (zoomOffset + steps).coerceIn(-6.0, 4.0)
            render(session, fix)
        } else ready.easeCamera(CameraUpdateFactory.zoomBy(steps), EASE_MS)
    }

    fun scrollBy(dx: Float, dy: Float) {
        following = false
        map?.scrollBy(-dx, -dy)
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        map = null
        style = null
        view.onPause()
        view.onStop()
        view.onDestroy()
    }

    /** Writes a source only when its contents changed, so a standing car redraws nothing. */
    private fun set(loaded: Style, id: String, json: String) {
        if (shown[id] == json) return
        shown[id] = json
        loaded.getSourceAs<GeoJsonSource>(id)?.setGeoJson(json)
    }

    private fun lines(all: List<List<GeoPoint>>): String {
        val features = JSONArray()
        for (points in all) {
            if (points.size < 2) continue
            val coordinates = JSONArray()
            points.forEach { coordinates.put(JSONArray().put(it.lon).put(it.lat)) }
            features.put(JSONObject().put("type", "Feature").put("properties", JSONObject())
                .put("geometry", JSONObject().put("type", "LineString").put("coordinates", coordinates)))
        }
        return collection(features)
    }

    private fun marker(point: GeoPoint, kind: String) = JSONObject().put("type", "Feature")
        .put("properties", JSONObject().put("kind", kind))
        .put("geometry", JSONObject().put("type", "Point").put("coordinates", JSONArray().put(point.lon).put(point.lat)))

    private fun collection(features: JSONArray) =
        JSONObject().put("type", "FeatureCollection").put("features", features).toString()

    private companion object {
        const val EASE_MS = 900
    }
}
