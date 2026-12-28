package dev.autobridge.navigation.route

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.design.ThemePalette
import dev.autobridge.diagnostics.FeatureGuard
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
import kotlin.math.abs
import kotlin.math.exp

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

    // The vehicle and the following camera move together, a frame at a time; see [frame].
    private val smoother = MotionSmoother()
    private val pace = FramePace()
    private var ticking = false
    private val onFrame = Choreographer.FrameCallback { nanos ->
        ticking = false
        step(nanos)
    }

    /** Where the camera is; null while it is somewhere the user put it. */
    private var camera: Camera? = null
    /** From where, and since when, the camera glides back to the vehicle. */
    private var glide: Pair<Camera, Long>? = null
    private var padding = IntArray(4)
    private var styleCheckedAt = 0L

    private data class Camera(val lat: Double, val lon: Double, val zoom: Double, val bearing: Double, val tilt: Double)

    /** Off after repeated failures: the vehicle then moves once per position, as it did before. */
    private val smooth get() = FeatureGuard.on(FeatureGuard.Feature.MOTION)
    private val texts by lazy { NativeTexts(context) }
    private var lookedAwayAt = 0L
    private val lowRam = context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true

    /** A small window: flat buildings and fewer frames. */
    var compact = false
        set(value) {
            if (field == value) return
            field = value
            view.setMaximumFps(if (value) 30 else 40)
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
    private var insetCards = 0

    /** The column of buttons at the right, which a framed route stays clear of. */
    var insetRight = 0
        set(value) {
            if (field == value) return
            field = value
            framed = null
        }

    /** The same column at the left instead. */
    var toolsLeft = 0
        set(value) {
            if (field == value) return
            field = value
            framed = null
        }

    /** The user moved the map by hand. */
    var onMoved: (() -> Unit)? = null

    init {
        MapLibre.getInstance(context.applicationContext)
        // A texture composes with the overlay drawn above it inside a virtual display.
        view = MapView(context, MapLibreMapOptions.createFromAttributes(context)
            // The theme's own ground until the style is there, not a bright flash at night.
            .foregroundLoadColor(HomeDashboardLook.current().palette.background)
            .textureMode(true).compassEnabled(false).logoEnabled(false).attributionEnabled(false)
            .camera(CameraPosition.Builder().target(LatLng(13.7563, 100.5018)).zoom(10.0).build()))
        view.onCreate(null)
        view.onStart()
        view.onResume()
        // A little above our own pace, which would otherwise fight with it over every frame.
        view.setMaximumFps(40)
        FeatureGuard.mapAlive(context, true)
        view.getMapAsync { ready ->
            if (destroyed) return@getMapAsync
            map = ready
            // A finger on the map stops the camera following, until recenter.
            ready.addOnCameraMoveStartedListener { reason ->
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                    lookAway()
                    onMoved?.invoke()
                }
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
            ready.addOnCameraIdleListener {
                // Every frame of the following camera ends here too.
                val now = SystemClock.elapsedRealtime()
                if (following && now - styleCheckedAt < STYLE_CHECK_MS) return@addOnCameraIdleListener
                styleCheckedAt = now
                palette?.let(::applyStyle)
            }
            palette?.let { applyStyle(it) }
        }
    }

    fun applyStyle(next: ThemePalette) {
        palette = next
        val ready = map ?: return
        val from = centre(ready).let { source?.at(it) ?: MapSource.of(it) }
        source = from
        val json = MapStyle.build(next, from.tiles, from.glyphs, threeD && !compact)
        val key = json + RouteSettings.current().marker
        if (key == styleKey) return
        styleKey = key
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

    /** The vehicle's picture where its heading is known; the plain dot stays otherwise. */
    private fun addArrow(loaded: Style, colors: ThemePalette) {
        val marker = RouteSettings.current().marker
        // A car seen from above needs more room than an arrow to be told from another.
        val dp = (if (compact) 30 else 44) + if (marker == VehicleMarker.ARROW) 0 else 14
        loaded.addImage("ab-arrow", VehicleMarkerIcon.draw(marker, (dp * context.resources.displayMetrics.density).toInt(), colors))
        (loaded.getLayer("position") as? CircleLayer)?.setFilter(Expression.not(Expression.has("bearing")))
        loaded.addLayer(SymbolLayer("ab-vehicle", MapStyle.VEHICLE_SOURCE).withProperties(
            PropertyFactory.iconImage("ab-arrow"),
            PropertyFactory.iconRotate(Expression.get("bearing")),
            PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),
            // A car lying flat on a tilted map is too short to be told from another.
            PropertyFactory.iconPitchAlignment(if (marker == VehicleMarker.ARROW) Property.ICON_PITCH_ALIGNMENT_MAP else Property.ICON_PITCH_ALIGNMENT_VIEWPORT),
            PropertyFactory.iconAllowOverlap(true),
            PropertyFactory.iconIgnorePlacement(true),
            // Paler while the position is only reckoned.
            PropertyFactory.iconOpacity(Expression.switchCase(Expression.toBool(Expression.get("estimated")),
                Expression.literal(0.55f), Expression.literal(1f)))
        ).withFilter(Expression.has("bearing")))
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
        camera = null
        lookedAwayAt = SystemClock.elapsedRealtime()
    }

    fun setInsets(left: Int, top: Int, bottom: Int = 0, right: Int = 0) {
        if (left == insetLeft && top == insetTop && bottom == insetBottom && right == insetCards) return
        insetLeft = left
        insetCards = right
        insetTop = top
        insetBottom = bottom
        framed = null
        render(session, fix)
    }

    fun render(state: SessionState, position: LocationFix?) {
        session = state
        fix = position
        val loaded = style ?: return
        RouteGeoJson.sources(state, position, pin).forEach { (id, json) ->
            if (!smooth || id != MapStyle.VEHICLE_SOURCE) set(loaded, id, json)
        }
        showTimes(loaded, state)
        if (state.phase == SessionPhase.PREVIEW) {
            // Frame the choice once, then leave the map to the user.
            val key = state.route
            if (key != null && framed !== key && view.width != 0) {
                framed = key
                camera = null
                frame(key)
            }
        } else {
            framed = null
            // While guiding, a map left alone comes back to the vehicle by itself.
            if (!following && state.phase == SessionPhase.ACTIVE && SystemClock.elapsedRealtime() - lookedAwayAt > RECENTER_AFTER_MS) {
                following = true
            }
        }
        if (smooth) {
            smoother.aim(state, position, SystemClock.elapsedRealtime())
            wake()
        } else {
            val at = RouteGeoJson.vehicle(state, position)
            if (at != null) follow(VehiclePose(at, RouteGeoJson.heading(state, position), false), 1.0, SystemClock.elapsedRealtime())
        }
    }

    private fun wake() {
        if (ticking || destroyed || style == null) return
        ticking = true
        Choreographer.getInstance().postFrameCallback(onFrame)
    }

    /**
     * One frame: the vehicle and the camera, moved by the same step. Frames are taken from every
     * second (or third) refresh of the screen and not by a clock, so each stays up equally long.
     */
    private fun step(nanos: Long) {
        val loaded = style ?: return
        if (destroyed) return
        val refresh = runCatching { view.display?.refreshRate }.getOrNull() ?: 60f
        if (!pace.due(nanos, refresh, if (compact || lowRam) 15 else 30)) return wake()
        // The screen's clock stops while the phone sleeps, the positions' does not.
        val now = (nanos + SystemClock.elapsedRealtimeNanos() - System.nanoTime()) / 1_000_000
        FeatureGuard.run(FeatureGuard.Feature.MOTION) {
            val pose = smoother.frame(now)
            set(loaded, MapStyle.VEHICLE_SOURCE, RouteGeoJson.vehicle(pose))
            val arrived = pose == null || follow(pose, pace.seconds, now)
            if (!smoother.settled || !arrived) wake() else pace.rest()
        }
    }

    /** Moves the following camera towards [pose]; true once it is where it should be. */
    private fun follow(pose: VehiclePose, seconds: Double, now: Long): Boolean {
        val ready = map ?: return true
        if (!following || session.phase == SessionPhase.PREVIEW || view.width == 0) return true
        val config = RouteSettings.current()
        val progress = session.progress.takeIf { session.guiding }
        val speed = (progress?.speedMps ?: fix?.speedMps ?: 0f).toDouble()
        val toNext = progress?.takeIf { !it.offRoute }?.distanceToNextM
        val zoom = zoomOffset + if (!config.autoZoom) 16.0 else CameraPlan.zoom(speed, toNext, progress == null && fix?.coarse == true)
        val tilt = when {
            !threeD -> 0.0
            config.autoZoom -> CameraPlan.tilt(session.guiding, speed, toNext)
            else -> if (session.guiding) 60.0 else 45.0
        }
        val last = camera ?: ready.cameraPosition.let {
            // Coming back from somewhere else: glide there instead of jumping.
            Camera(it.target?.latitude ?: pose.point.lat, it.target?.longitude ?: pose.point.lon, it.zoom, it.bearing, it.tilt)
                .also { from -> glide = from to now }
        }
        val bearing = if (config.headingUp) pose.bearingDeg?.toDouble() ?: last.bearing else 0.0
        val ease = 1 - exp(-seconds / ZOOM_S)
        val goal = Camera(pose.point.lat, pose.point.lon, last.zoom + (zoom - last.zoom) * ease, bearing, last.tilt + (tilt - last.tilt) * ease)
        val next = glide?.let { (from, since) ->
            val t = ((now - since) / EASE_MS.toDouble()).coerceIn(0.0, 1.0)
            if (t >= 1) glide = null
            val part = t * t * (3 - 2 * t)
            fun mix(a: Double, b: Double) = a + (b - a) * part
            Camera(mix(from.lat, goal.lat), mix(from.lon, goal.lon), mix(from.zoom, zoom),
                Geo.wrap(from.bearing + Geo.turn(from.bearing, goal.bearing) * part), mix(from.tilt, tilt))
        } ?: goal
        val pad = intArrayOf(insetLeft, insetTop + if (config.headingUp) view.height / 4 else 0, insetCards, insetBottom)
        if (!pad.contentEquals(padding) || next != last || camera == null) {
            padding = pad
            ready.moveCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder()
                .target(LatLng(next.lat, next.lon)).zoom(next.zoom).bearing(next.bearing).tilt(next.tilt)
                .padding(pad.map { it.toDouble() }.toDoubleArray()).build()))
        }
        camera = next
        return glide == null && abs(next.zoom - zoom) < 0.01 && abs(next.tilt - tilt) < 0.2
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
                bounds.build(), intArrayOf(maxOf(insetLeft, toolsLeft) + pad, insetTop + pad, maxOf(insetRight, insetCards) + pad, insetBottom + pad), 0.0, 0.0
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
        camera = null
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
        Choreographer.getInstance().removeFrameCallback(onFrame)
        FeatureGuard.mapAlive(context, false)
        pace.report()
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
        const val STYLE_CHECK_MS = 2_000L
        const val ZOOM_S = 0.6
    }
}
