package dev.autobridge.navigation.route

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.util.Log
import dev.autobridge.design.ThemePalette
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
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.json.JSONArray
import org.json.JSONObject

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
    private var source: MapSource? = null
    private val shown = HashMap<String, String>()
    private var framed: Any? = null
    private var session = SessionState()
    private var fix: LocationFix? = null
    private var destroyed = false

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
            view.setMaximumFps(if (value) 20 else 30)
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
            // A finger on the map stops the camera following, until recenter.
            ready.addOnCameraMoveStartedListener { reason ->
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) lookAway()
            }
            ready.addOnMapClickListener { at ->
                pickRoute(ready, at)
                false
            }
            ready.addOnMapLongClickListener { at ->
                val listener = onLongPress ?: return@addOnMapLongClickListener false
                listener(GeoPoint(at.latitude, at.longitude))
                true
            }
            // Into or out of a downloaded region: the same style over other tiles.
            ready.addOnCameraIdleListener { palette?.let(::applyStyle) }
            palette?.let { applyStyle(it) }
        }
    }

    fun applyStyle(next: ThemePalette) {
        palette = next
        val ready = map ?: return
        val from = centre(ready).let { source?.at(it) ?: MapSource.of(it) }
        source = from
        val json = MapStyle.build(next, from.tiles, from.glyphs, threeD && !compact)
        if (json == styleKey) return
        styleKey = json
        style = null
        shown.clear()
        ready.setStyle(Style.Builder().fromJson(json)) { loaded ->
            if (destroyed) return@setStyle
            style = loaded
            addArrow(loaded, next)
            framed = null
            render(session, fix)
        }
    }

    private fun centre(ready: MapLibreMap): GeoPoint {
        // Before the first camera move the vehicle says better than the start position where the map will be.
        if (style == null && following) RouteGeoJson.vehicle(session, fix)?.let { return it }
        return ready.cameraPosition.target?.let { GeoPoint(it.latitude, it.longitude) } ?: GeoPoint(0.0, 0.0)
    }

    /** The vehicle as an arrow where its heading is known; the plain dot stays otherwise. */
    private fun addArrow(loaded: Style, colors: ThemePalette) {
        val size = ((if (compact) 30 else 44) * context.resources.displayMetrics.density).toInt()
        val arrow = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val s = size.toFloat()
        val path = Path().apply {
            moveTo(s * 0.5f, s * 0.06f)
            lineTo(s * 0.88f, s * 0.92f)
            lineTo(s * 0.5f, s * 0.72f)
            lineTo(s * 0.12f, s * 0.92f)
            close()
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colors.accent }
        Canvas(arrow).apply {
            drawPath(path, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeJoin = Paint.Join.ROUND
            paint.strokeWidth = s * 0.08f
            paint.color = 0xFFFFFFFF.toInt()
            drawPath(path, paint)
        }
        loaded.addImage("ab-arrow", arrow)
        (loaded.getLayer("markers") as? CircleLayer)?.setFilter(
            Expression.not(Expression.all(
                Expression.eq(Expression.get("kind"), Expression.literal("vehicle")), Expression.has("bearing")
            ))
        )
        loaded.addLayer(SymbolLayer("ab-vehicle", MapStyle.MARKER_SOURCE).withProperties(
            PropertyFactory.iconImage("ab-arrow"),
            PropertyFactory.iconRotate(Expression.get("bearing")),
            PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),
            PropertyFactory.iconAllowOverlap(true),
            PropertyFactory.iconIgnorePlacement(true)
        ).withFilter(Expression.all(
            Expression.eq(Expression.get("kind"), Expression.literal("vehicle")), Expression.has("bearing")
        )))
    }

    /** Each offered route's time, written on it. */
    private fun showTimes(loaded: Style, state: SessionState) {
        val colors = palette ?: return
        val features = JSONArray()
        if (state.phase == SessionPhase.PREVIEW) state.routes.forEachIndexed { index, route ->
            val at = RoutePick.labelPoint(route, state.routes.filterIndexed { i, _ -> i != index })
            features.put(JSONObject().put("type", "Feature")
                .put("properties", JSONObject().put("label", texts.duration(route.durationSec)).put("chosen", index == state.selected))
                .put("geometry", JSONObject().put("type", "Point").put("coordinates", JSONArray().put(at.lon).put(at.lat))))
        }
        val data = JSONObject().put("type", "FeatureCollection").put("features", features).toString()
        val source = loaded.getSourceAs<GeoJsonSource>(TIMES)
        if (source != null) source.setGeoJson(data) else {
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
        lookedAwayAt = SystemClock.elapsedRealtime()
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
        RouteGeoJson.sources(state, position, pin).forEach { (id, json) -> set(loaded, id, json) }
        showTimes(loaded, state)
        camera(state, RouteGeoJson.vehicle(state, position), position, state.progress.takeIf { state.guiding })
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
        val nearTurn = progress != null && progress.distanceToNextM < 200
        val auto = when {
            !config.autoZoom -> 16.0
            nearTurn -> 17.0
            // A rough position is shown with more of the surroundings.
            !state.guiding && position?.coarse == true -> 15.0
            speed > 22 -> 14.0
            speed > 12 -> 15.0
            else -> 16.5
        }
        val heading = progress?.bearingDeg ?: position?.bearingDeg?.takeIf { speed >= 1.5f }
        val camera = CameraPosition.Builder()
            .target(LatLng(vehicle.lat, vehicle.lon))
            .zoom(auto + zoomOffset)
            .tilt(if (!threeD) 0.0 else if (state.guiding) 60.0 else 45.0)
        if (!config.headingUp) camera.bearing(0.0) else heading?.let { camera.bearing(it.toDouble()) }
        @Suppress("DEPRECATION")
        ready.setPadding(insetLeft, insetTop + if (config.headingUp) view.height / 4 else 0, 0, insetBottom)
        ready.easeCamera(CameraUpdateFactory.newCameraPosition(camera.build()), EASE_MS)
    }

    /** Every offered route (or the one followed), flat and north up, clear of the cards. */
    private fun frame(route: Route) {
        val ready = map ?: return
        val bounds = LatLngBounds.Builder()
        val all = if (session.phase == SessionPhase.PREVIEW) session.routes else listOf(route)
        all.forEach { each -> each.points.forEach { bounds.include(LatLng(it.lat, it.lon)) } }
        // The place itself can stand off the road the route ends on.
        session.destination?.let { bounds.include(LatLng(it.point.lat, it.point.lon)) }
        val pad = minOf(view.width, view.height) / 12
        @Suppress("DEPRECATION")
        ready.setPadding(0, 0, 0, 0)
        runCatching {
            // Asked flat: fitting a tilted or turned camera zooms far too wide.
            val camera = ready.getCameraForLatLngBounds(
                bounds.build(), intArrayOf(insetLeft + pad, insetTop + pad, insetRight + pad, insetBottom + pad), 0.0, 0.0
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

    /** Looks at a chosen place, leaving the vehicle until [recenter]. */
    fun show(point: GeoPoint) {
        following = false
        map?.easeCamera(CameraUpdateFactory.newLatLngZoom(LatLng(point.lat, point.lon), 15.0), EASE_MS)
    }

    /** Which way the camera looks, for a compass. */
    val bearing: Float get() = map?.cameraPosition?.bearing?.toFloat() ?: 0f

    fun recenter() {
        following = true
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
        const val TIMES = "ab-times"
        const val RECENTER_AFTER_MS = 10_000L
    }
}
