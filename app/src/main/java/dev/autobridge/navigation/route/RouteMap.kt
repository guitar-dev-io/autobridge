package dev.autobridge.navigation.route

import android.animation.ValueAnimator
import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.animation.LinearInterpolator
import dev.autobridge.design.ThemePalette
import dev.autobridge.navigation.offline.OfflineRegions
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.json.JSONArray
import org.json.JSONObject

/**
 * One MapLibre view that shows the session: route, driven part, alternatives, markers and the
 * vehicle, and follows the vehicle until the user moves the map. Main thread only.
 *
 * [texture] composes with an overlay drawn above it inside a virtual display, which the car needs.
 * On the phone's own screen a surface is quicker, and the map moves at up to 60 frames a second.
 */
class RouteMap(private val context: Context, private val texture: Boolean = true) {
    val view: MapView
    private var map: MapLibreMap? = null
    private var style: Style? = null
    private var styleKey: String? = null
    private var palette: ThemePalette? = null
    private var source: MapSource? = null
    private val shown = HashMap<String, String>()
    private var framed: Any? = null
    private var session = SessionState()
    private var fix: LocationFix? = null
    private var destroyed = false
    private var places: Set<MapPlace>? = null

    /** The vehicle as last drawn, which moves on to each new position instead of jumping there. */
    private var drawnAt: GeoPoint? = null
    private var drawnHeading: Float? = null
    private var drawnProgress: RouteProgress? = null

    /** The progress before [drawnProgress]: where the glide now under way set out from. */
    private var leftProgress: RouteProgress? = null
    private var drawnRoute: Route? = null
    private var glide: ValueAnimator? = null

    /** Off while the user is looking around; [recenter] turns it back on. */
    var following = true
        private set

    private var zoomOffset = 0.0
    private val texts by lazy { NativeTexts(context) }
    private var lookedAwayAt = 0L
    private val lowRam = context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true

    /** A small window: flat buildings and fewer frames. */
    var compact = false
        set(value) {
            if (field == value) return
            field = value
            pace()
            palette?.let(::applyStyle)
        }

    /** Tilt and raised buildings, unless the device or the window is too small for them. */
    private val threeD get() = RouteSettings.current().perspective && !lowRam

    /** A picked place, marked until a route to somewhere replaces it. */
    var pin: GeoPoint? = null
        set(value) {
            if (field == value) return
            field = value
            render(session, fix)
        }

    /** Search results, numbered in this order. */
    var results: List<GeoPoint> = emptyList()
        set(value) {
            if (field == value) return
            field = value
            style?.let(::showResults)
        }

    /** Named places in the tiles at hand that match [query], nearest the middle first: what can be found with no network. */
    fun named(query: String): List<Suggestion> {
        val ready = map ?: return emptyList()
        val tiles = style?.getSourceAs<org.maplibre.android.style.sources.VectorSource>(MapStyle.TILES) ?: return emptyList()
        val middle = centre(ready)
        return runCatching {
            tiles.querySourceFeatures(arrayOf("poi", "place"), null).mapNotNull { feature ->
                val name = listOf("name", "name:th", "name:en").firstNotNullOfOrNull { key ->
                    feature.properties()?.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.contains(query.trim(), ignoreCase = true) }
                } ?: return@mapNotNull null
                val at = feature.geometry() as? org.maplibre.geojson.Point ?: return@mapNotNull null
                Suggestion(Destination(GeoPoint(at.latitude(), at.longitude()), name),
                    feature.properties()?.get("subclass")?.takeIf { it.isJsonPrimitive }?.asString)
            }.sortedBy { Geo.distance(middle, it.place.point) }.distinctBy { it.place.label }.take(8)
        }.getOrDefault(emptyList())
    }

    /** A tap on one of [results]. */
    var onResult: ((Int) -> Unit)? = null

    /** The user moved the map away from the vehicle. */
    var onLookAway: (() -> Unit)? = null

    /** The position under a point of the view, for a surface that reports taps as pixels. */
    fun pointAt(x: Float, y: Float): GeoPoint? =
        map?.projection?.fromScreenLocation(android.graphics.PointF(x, y))?.let { GeoPoint(it.latitude, it.longitude) }

    /** A long press on the map; only a map that can be touched gets them. */
    var onLongPress: ((GeoPoint) -> Unit)? = null

    /** Pixels of the view covered by cards, which the camera keeps the vehicle out of. */
    private var insetLeft = 0
    private var insetTop = 0
    private var insetBottom = 0

    /** The column of buttons at the right, which a framed route stays clear of. */
    var insetRight = 0
        set(value) {
            if (field == value) return
            field = value
            framed = null
        }

    init {
        MapLibre.getInstance(context.applicationContext)
        view = MapView(context, MapLibreMapOptions.createFromAttributes(context)
            .textureMode(texture).compassEnabled(false).logoEnabled(false).attributionEnabled(false)
            .camera(CameraPosition.Builder().target(LatLng(13.7563, 100.5018)).zoom(10.0).build()))
        view.onCreate(null)
        view.onStart()
        view.onResume()
        pace()
        view.getMapAsync { ready ->
            if (destroyed) return@getMapAsync
            map = ready
            // A finger on the map stops the camera following, until recenter.
            ready.addOnCameraMoveStartedListener { reason ->
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) lookAway()
            }
            ready.addOnMapClickListener { at ->
                pickResult(ready, at)
                pickRoute(ready, at)
                false
            }
            ready.addOnMapLongClickListener { at ->
                val listener = onLongPress ?: return@addOnMapLongClickListener false
                listener(GeoPoint(at.latitude, at.longitude))
                true
            }
            // Into or out of a downloaded region: the same style over other tiles.
            ready.addOnCameraIdleListener {
                if (source != null && source != sourceAt(ready)) palette?.let(::applyStyle)
            }
            palette?.let { applyStyle(it) }
        }
    }

    private var paced = 0

    /** Half the frames in a small window, on the car, and on a phone that is getting hot. */
    private fun pace() {
        val hot = !texture && android.os.Build.VERSION.SDK_INT >= 29 &&
            (context.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_MODERATE
        val wanted = if (compact) 20 else if (texture || hot) 30 else 60
        if (wanted == paced) return
        paced = wanted
        view.setMaximumFps(wanted)
    }

    private fun sourceAt(ready: MapLibreMap): MapSource = centre(ready).let { source?.at(it) ?: MapSource.of(it) }

    fun applyStyle(next: ThemePalette) {
        palette = next
        val ready = map ?: return
        if (destroyed) return
        // Not from the tile server first and from the downloaded map a moment later: that is two maps drawn.
        if (!OfflineRegions.ready) {
            view.postDelayed({ palette?.let(::applyStyle) }, 50L)
            return
        }
        val from = sourceAt(ready)
        source = from
        val json = MapStyle.build(next, from.tiles, from.glyphs, threeD && !compact, arrow = true,
            places = if (compact) emptySet() else MapPlace.entries.toSet())
        if (json == styleKey) return
        styleKey = json
        style = null
        shown.clear()
        aimed = null
        val built = Style.Builder().fromJson(json)
        MapIcons.pictures(next, context.resources.displayMetrics.density, if (compact) 30 else 44)
            .forEach { (name, picture) -> built.withImage(name, picture) }
        places = null
        ready.setStyle(built) { loaded ->
            if (destroyed) return@setStyle
            style = loaded
            framed = null
            showResults(loaded)
            render(session, fix)
        }
    }

    private fun showResults(loaded: Style) {
        val colors = palette ?: return
        val features = JSONArray()
        results.forEachIndexed { index, at ->
            features.put(JSONObject().put("type", "Feature")
                .put("properties", JSONObject().put("label", "${index + 1}"))
                .put("geometry", JSONObject().put("type", "Point").put("coordinates", JSONArray().put(at.lon).put(at.lat))))
        }
        val data = JSONObject().put("type", "FeatureCollection").put("features", features).toString()
        val source = loaded.getSourceAs<GeoJsonSource>(RESULTS)
        if (source != null) return source.setGeoJson(data)
        loaded.addSource(GeoJsonSource(RESULTS, data))
        loaded.addLayer(CircleLayer("$RESULTS-dot", RESULTS).withProperties(
            PropertyFactory.circleRadius(14f), PropertyFactory.circleColor(colors.danger),
            PropertyFactory.circleStrokeWidth(2f), PropertyFactory.circleStrokeColor(colors.background)
        ))
        loaded.addLayer(SymbolLayer(RESULTS, RESULTS).withProperties(
            PropertyFactory.textField(Expression.get("label")),
            PropertyFactory.textFont(arrayOf("Noto Sans Regular")),
            PropertyFactory.textSize(14f),
            PropertyFactory.textColor(colors.background),
            PropertyFactory.textAllowOverlap(true)
        ))
    }

    private fun pickResult(ready: MapLibreMap, at: LatLng) {
        val reach = ready.projection.getMetersPerPixelAtLatitude(at.latitude) * 28 * context.resources.displayMetrics.density
        val here = GeoPoint(at.latitude, at.longitude)
        val nearest = results.indices.minByOrNull { Geo.distance(results[it], here) } ?: return
        if (Geo.distance(results[nearest], here) <= reach) onResult?.invoke(nearest)
    }

    private fun centre(ready: MapLibreMap): GeoPoint {
        // Before the first camera move the vehicle says better than the start position where the map will be.
        if (style == null && following) RouteGeoJson.vehicle(session, fix)?.let { return it }
        return ready.cameraPosition.target?.let { GeoPoint(it.latitude, it.longitude) } ?: GeoPoint(0.0, 0.0)
    }

    private var timed: Triple<Boolean, List<Route>, Int>? = null

    /** Each offered route's time, written on it. */
    private fun showTimes(loaded: Style, state: SessionState) {
        val colors = palette ?: return
        val key = Triple(state.phase == SessionPhase.PREVIEW, state.routes, state.selected)
        // Where each time goes is a search along every route: once for a set of routes.
        if (shown[TIMES] != null && timed?.let { it.first == key.first && it.second === key.second && it.third == key.third } == true) return
        timed = key
        val features = JSONArray()
        if (state.phase == SessionPhase.PREVIEW) state.routes.forEachIndexed { index, route ->
            val at = RoutePick.labelPoint(route, state.routes.filterIndexed { i, _ -> i != index })
            features.put(JSONObject().put("type", "Feature")
                .put("properties", JSONObject().put("label", texts.duration(route.durationSec)).put("chosen", index == state.selected))
                .put("geometry", JSONObject().put("type", "Point").put("coordinates", JSONArray().put(at.lon).put(at.lat))))
        }
        val data = JSONObject().put("type", "FeatureCollection").put("features", features).toString()
        val source = loaded.getSourceAs<GeoJsonSource>(TIMES)
        if (source != null) set(loaded, TIMES, data) else {
            shown[TIMES] = data
            loaded.addSource(GeoJsonSource(TIMES, data))
            loaded.addLayer(SymbolLayer(TIMES, TIMES).withProperties(
                PropertyFactory.textField(Expression.get("label")),
                PropertyFactory.textFont(arrayOf("Noto Sans Regular")),
                PropertyFactory.textSize(15f),
                // The accent would vanish on the chosen route's own line.
                PropertyFactory.textColor(colors.text),
                PropertyFactory.textHaloColor(colors.background),
                PropertyFactory.textHaloWidth(2.5f),
                PropertyFactory.textAllowOverlap(true)
            ))
        }
    }

    /** A tap on an offered route chooses it. */
    fun pickRouteAt(x: Float, y: Float) {
        val ready = map ?: return
        pickRoute(ready, ready.projection.fromScreenLocation(android.graphics.PointF(x, y)))
    }

    private fun pickRoute(ready: MapLibreMap, at: LatLng) {
        if (session.phase != SessionPhase.PREVIEW) return
        val reach = ready.projection.getMetersPerPixelAtLatitude(at.latitude) * 28 * context.resources.displayMetrics.density
        RoutePick.nearest(session.routes, GeoPoint(at.latitude, at.longitude), reach)?.let { NativeNavigation.session.select(it) }
    }

    private fun lookAway() {
        following = false
        aimed = null
        lookedAwayAt = SystemClock.elapsedRealtime()
        onLookAway?.invoke()
    }

    fun setInsets(left: Int, top: Int, bottom: Int = 0) {
        if (left == insetLeft && top == insetTop && bottom == insetBottom) return
        insetLeft = left
        insetTop = top
        insetBottom = bottom
        framed = null
        render(session, fix)
    }

    fun render(state: SessionState, position: LocationFix?) {
        session = state
        fix = position
        val loaded = style ?: return
        pace()
        showPlaces(loaded, state)
        val vehicle = RouteGeoJson.vehicle(state, position)
        val heading = RouteGeoJson.heading(state, position)
        val glides = glides(vehicle)
        // The road behind a gliding vehicle turns "driven" when the vehicle has got there, not before.
        // Drawing again on the way there (a card changed) is not a new position.
        if (drawnProgress !== state.progress) leftProgress = drawnProgress
        val passed = leftProgress.takeIf { glides && drawnRoute === state.route } ?: state.progress
        RouteGeoJson.sources(state, position, pin, passed).forEach { (id, json) ->
            if (id != MapStyle.MARKER_SOURCE || !glides) set(loaded, id, json)
        }
        if (glides) glideTo(vehicle!!, heading) else if (vehicle != drawnAt || heading != drawnHeading) {
            glide?.cancel()
            drawnAt = vehicle
            drawnHeading = heading
        }
        drawnProgress = state.progress
        drawnRoute = state.route
        showTimes(loaded, state)
        camera(state, RouteGeoJson.vehicle(state, position), position, state.progress.takeIf { state.guiding })
    }

    /** A step of ordinary driving; anything longer is a new place, and shown as one. */
    private fun glides(to: GeoPoint?): Boolean {
        val from = drawnAt ?: return false
        if (to == null || compact || lowRam || session.phase != SessionPhase.ACTIVE) return false
        // On its way there already: another reason to draw must not stop it.
        return glide?.isRunning == true || Geo.distance(from, to) in 0.5..GLIDE_MAX_M
    }

    private var glideEnd: GeoPoint? = null

    private fun glideTo(to: GeoPoint, heading: Float?) {
        if (glide?.isRunning == true && glideEnd == to) return
        glide?.cancel()
        val from = drawnAt ?: return
        val turnFrom = drawnHeading
        // The short way round.
        val turn = if (turnFrom != null && heading != null) ((heading - turnFrom + 540f) % 360f) - 180f else 0f
        glideEnd = to
        var last = 0L
        glide = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = GLIDE_MS
            interpolator = LinearInterpolator()
            addUpdateListener { step ->
                val loaded = style ?: return@addUpdateListener
                val t = step.animatedValue as Float
                val now = SystemClock.elapsedRealtime()
                if (t < 1f && now - last < GLIDE_STEP_MS) return@addUpdateListener
                last = now
                val at = GeoPoint(from.lat + (to.lat - from.lat) * t, from.lon + (to.lon - from.lon) * t)
                drawnAt = at
                drawnHeading = if (turnFrom != null && heading != null) (turnFrom + turn * t + 360f) % 360f else heading
                set(loaded, MapStyle.MARKER_SOURCE, RouteGeoJson.markers(session, pin, at, drawnHeading))
            }
            start()
        }
    }

    private fun showPlaces(loaded: Style, state: SessionState) {
        val wanted = MapPlace.wanted(state, fix?.speedMps ?: 0f)
        if (compact || wanted == places) return
        places = wanted
        (loaded.getLayer("places") as? SymbolLayer)?.setFilter(
            Expression.`in`(Expression.get("subclass"), Expression.literal(wanted.map { it.subclass }.toTypedArray<Any>()))
        )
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
        // While guiding, a map left alone comes back to the vehicle by itself.
        if (!following && state.phase == SessionPhase.ACTIVE && SystemClock.elapsedRealtime() - lookedAwayAt > RECENTER_AFTER_MS) {
            following = true
        }
        if (!following || vehicle == null) return
        val config = RouteSettings.current()
        val speed = position?.speedMps ?: 0f
        val scene = MapCamera.scene(state, speed)
        // A rough position is shown with more of the surroundings.
        val auto = if (config.autoZoom && !state.guiding && position?.coarse == true) 15.0
            else MapCamera.zoom(scene, speed, progress?.distanceToNextM, config.autoZoom)
        val heading = progress?.bearingDeg ?: position?.bearingDeg?.takeIf { speed >= 1.5f }
        val camera = CameraPosition.Builder()
            .target(LatLng(vehicle.lat, vehicle.lon))
            .zoom(auto + zoomOffset)
            .tilt(if (threeD) MapCamera.tilt(scene, state.guiding) else 0.0)
        if (!config.headingUp) camera.bearing(0.0) else heading?.let { camera.bearing(it.toDouble()) }
        val top = insetTop + if (config.headingUp) view.height / 4 else 0
        val aim = Aim(vehicle, camera.build(), listOf(insetLeft, top, insetBottom))
        // Standing still, a position wavers by a few metres; the map does not follow that, nor draw itself again for nothing.
        if (aimed?.near(aim, if (speed >= 1.5f) 0.5 else WAVER_M) == true) return
        aimed = aim
        @Suppress("DEPRECATION")
        ready.setPadding(insetLeft, top, 0, insetBottom)
        // Steady while driving, in step with the vehicle; easing would pull it back every second.
        val steady = state.phase == SessionPhase.ACTIVE
        ready.easeCamera(CameraUpdateFactory.newCameraPosition(aim.camera), if (steady) GLIDE_MS.toInt() else EASE_MS, !steady)
    }

    /** Where the camera was last sent while following. */
    private var aimed: Aim? = null

    private class Aim(val at: GeoPoint, val camera: CameraPosition, val insets: List<Int>) {
        fun near(next: Aim, metres: Double) = insets == next.insets && camera.zoom == next.camera.zoom && camera.tilt == next.camera.tilt &&
            camera.bearing == next.camera.bearing && Geo.distance(at, next.at) < metres
    }

    /** Every offered route (or the one followed), flat and north up, clear of the cards. */
    private fun frame(route: Route) {
        val ready = map ?: return
        aimed = null
        val bounds = LatLngBounds.Builder()
        val all = if (session.phase == SessionPhase.PREVIEW) session.routes else listOf(route)
        all.forEach { each -> each.points.forEach { bounds.include(LatLng(it.lat, it.lon)) } }
        // The place itself can stand off the road the route ends on.
        session.destination?.let { bounds.include(LatLng(it.point.lat, it.point.lon)) }
        fit(ready, bounds.build())
    }

    private fun fit(ready: MapLibreMap, bounds: LatLngBounds) {
        val pad = minOf(view.width, view.height) / 12
        @Suppress("DEPRECATION")
        ready.setPadding(0, 0, 0, 0)
        runCatching {
            // Asked flat: fitting a tilted or turned camera zooms far too wide.
            val camera = ready.getCameraForLatLngBounds(
                bounds, intArrayOf(insetLeft + pad, insetTop + pad, insetRight + pad, insetBottom + pad), 0.0, 0.0
            )
            if (camera != null) ready.easeCamera(CameraUpdateFactory.newCameraPosition(camera), EASE_MS)
        }.onFailure { Log.w("AutoBridgeRoute", "cannot frame the route", it) }
    }

    /** The whole route, north up, until [recenter]. */
    fun overview() {
        val route = session.route ?: return
        lookAway()
        frame(route)
    }

    /** Every one of [points] and the vehicle, north up, until [recenter]. */
    fun showAll(points: List<GeoPoint>) {
        val ready = map ?: return
        val all = (points + listOfNotNull(RouteGeoJson.vehicle(session, fix))).distinct()
        if (points.size < 2 && all.size < 2) return points.forEach(::show)
        lookAway()
        fit(ready, LatLngBounds.Builder().apply { all.forEach { include(LatLng(it.lat, it.lon)) } }.build())
    }

    /** Looks at a chosen place, leaving the vehicle until [recenter]. */
    fun show(point: GeoPoint) {
        following = false
        aimed = null
        val ready = map ?: return
        val there = CameraUpdateFactory.newLatLngZoom(LatLng(point.lat, point.lon), 15.0)
        // Gliding across town draws every street on the way, and then the ones asked for.
        if (Geo.distance(centre(ready), point) > GLIDE_ACROSS_M) ready.moveCamera(there) else ready.easeCamera(there, EASE_MS)
    }

    /** Which way the camera looks, for a compass. */
    val bearing: Float get() = map?.cameraPosition?.bearing?.toFloat() ?: 0f

    fun recenter() {
        following = true
        aimed = null
        zoomOffset = 0.0
        render(session, fix)
    }

    fun zoomBy(steps: Double) {
        val ready = map ?: return
        // With no vehicle to follow, or a framed preview, there is no following camera to carry the offset.
        if (following && session.phase != SessionPhase.PREVIEW && RouteGeoJson.vehicle(session, fix) != null) {
            zoomOffset = (zoomOffset + steps).coerceIn(-6.0, 4.0)
            render(session, fix)
        } else ready.easeCamera(CameraUpdateFactory.zoomBy(steps), EASE_MS)
    }

    fun scrollBy(dx: Float, dy: Float) {
        lookAway()
        map?.scrollBy(-dx, -dy)
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        glide?.cancel()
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

    private companion object {
        const val EASE_MS = 900
        const val GLIDE_MS = 1_000L
        const val GLIDE_STEP_MS = 50L
        const val GLIDE_ACROSS_M = 3_000.0
        const val WAVER_M = 5.0
        const val GLIDE_MAX_M = 100.0
        const val TIMES = "ab-times"
        const val RESULTS = "ab-results"
        const val RECENTER_AFTER_MS = 10_000L
    }
}
