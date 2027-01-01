package dev.autobridge.navigation.route

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.design.ThemePalette
import dev.autobridge.diagnostics.FeatureGuard
import dev.autobridge.display.SystemStats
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
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.exp

/**
 * One MapLibre view that shows the session: route, driven part, alternatives, markers and the
 * vehicle, and follows the vehicle until the user moves the map. Main thread only.
 *
 * [texture] composes with an overlay drawn above it inside a virtual display, which the car needs.
 * On the phone's own screen a surface is quicker, and the map moves at up to 60 frames a second.
 */
class RouteMap(private val context: Context, private val texture: Boolean = true, private val car: Boolean = false) {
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

    /** Off while the user is looking around; [recenter] turns it back on. */
    var following = true
        private set

    private var zoomOffset = 0.0

    // The vehicle and the following camera move together, a frame at a time; see [frame].
    private val smoother = MotionSmoother()
    private val frames = FramePace()
    private var cutAt = 0L
    private var pose: VehiclePose? = null

    /** What [show] put on the screen, until the map is moved: kept in view when the cards change size. */
    private var looked: GeoPoint? = null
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

    /** A fuel station or another place the map itself shows was tapped. */
    var onPlace: ((TappedPlace) -> Unit)? = null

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
        view = MapView(context, MapLibreMapOptions.createFromAttributes(context)
            // The theme's own ground until the style is there, not a bright flash at night.
            .foregroundLoadColor(HomeDashboardLook.current().palette.background)
            .textureMode(texture).compassEnabled(false).logoEnabled(false).attributionEnabled(false)
            .camera(CameraPosition.Builder().target(LatLng(13.7563, 100.5018)).zoom(10.0).build()))
        view.onCreate(null)
        view.onStart()
        view.onResume()
        pace()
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
            // Turned by hand, the map takes the vehicle with it; following, each step does.
            ready.addOnCameraMoveListener { if (!following || session.phase == SessionPhase.PREVIEW) style?.let(::place) }
            ready.addOnMapClickListener { at ->
                val place = onPlace?.let { placeNear(ready, ready.projection.toScreenLocation(at)) }
                if (place != null && session.phase != SessionPhase.PREVIEW) onPlace?.invoke(place)
                else {
                    pickResult(ready, at)
                    pickRoute(ready, at)
                }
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
                if (source != null && source != sourceAt(ready)) palette?.let(::applyStyle)
            }
            palette?.let { applyStyle(it) }
        }
    }

    private var pace: MapPace? = null
    private var heat = SystemStats.Heat.OK
    private var heatAt = 0L

    private fun pace() {
        val now = SystemClock.elapsedRealtime()
        // The battery's own temperature too: at 46 degrees the system still called the phone cool.
        if (pace == null || now - heatAt > HEAT_EVERY_MS) {
            heatAt = now
            heat = SystemStats.read(context).heat
        }
        val wanted = MapPace.of(car = texture, compact, MapCamera.scene(session, fix?.speedMps ?: 0f), heat)
        if (wanted == pace) return
        pace = wanted
        view.setMaximumFps(wanted.fps)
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
        val marker = RouteSettings.current().marker
        val placeScale = if (car && !compact) MapIcons.CAR_SCALE else 1f
        val json = MapStyle.build(next, from.tiles, from.glyphs, threeD && !compact, arrow = true,
            standing = marker != VehicleMarker.ARROW, places = if (compact) emptySet() else MapPlace.entries.toSet(),
            placeScale = placeScale)
        val key = json + marker
        if (key == styleKey) return
        styleKey = key
        style = null
        shown.clear()
        val built = Style.Builder().fromJson(json)
        MapIcons.pictures(next, context.resources.displayMetrics.density, if (compact) 30 else 44,
            scale = placeScale)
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
        loaded.addLayer(SymbolLayer(RESULTS, RESULTS).withProperties(
            PropertyFactory.iconImage(MapStyle.PIN_RESULT),
            PropertyFactory.iconAnchor(Property.ICON_ANCHOR_BOTTOM),
            PropertyFactory.iconAllowOverlap(true),
            PropertyFactory.textField(Expression.get("label")),
            PropertyFactory.textFont(arrayOf("Noto Sans Regular")),
            PropertyFactory.textSize(14f),
            PropertyFactory.textColor(android.graphics.Color.WHITE),
            // Into the pin's head.
            PropertyFactory.textOffset(arrayOf(0f, -MapIcons.PIN_HEAD_DP / 14f)),
            PropertyFactory.textAllowOverlap(true),
            // The first is the best: its pin stands before the others.
            PropertyFactory.symbolSortKey(Expression.product(Expression.literal(-1), Expression.toNumber(Expression.get("label"))))
        ))
    }

    private fun pickResult(ready: MapLibreMap, at: LatLng) {
        val reach = ready.projection.getMetersPerPixelAtLatitude(at.latitude) * 28 * context.resources.displayMetrics.density
        val here = GeoPoint(at.latitude, at.longitude)
        val nearest = results.indices.minByOrNull { Geo.distance(results[it], here) } ?: return
        if (Geo.distance(results[nearest], here) <= reach) onResult?.invoke(nearest)
    }

    /** Where the user moved the map to; null while it follows the vehicle. */
    val lookingAt: GeoPoint? get() = if (following) null else map?.let(::centre)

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
    /** The place whose picture is under a point of the view. */
    fun placeAt(x: Float, y: Float): TappedPlace? = map?.let { placeNear(it, android.graphics.PointF(x, y)) }

    private fun placeNear(ready: MapLibreMap, at: android.graphics.PointF): TappedPlace? {
        // A finger is wider than the picture, all the more on a car's screen.
        val reach = 24 * context.resources.displayMetrics.density
        val around = android.graphics.RectF(at.x - reach, at.y - reach, at.x + reach, at.y + reach)
        return ready.queryRenderedFeatures(around, MapStyle.PLACES_LAYER, MapStyle.FUEL_LAYER).mapNotNull { feature ->
            val kind = MapPlace.entries.firstOrNull { it.subclass == text(feature, "subclass") } ?: return@mapNotNull null
            val point = feature.geometry() as? org.maplibre.geojson.Point ?: return@mapNotNull null
            TappedPlace(kind, GeoPoint(point.latitude(), point.longitude()), text(feature, "name:th").takeIf { thai } ?: text(feature, "name"))
        }.minByOrNull {
            val seen = ready.projection.toScreenLocation(LatLng(it.point.lat, it.point.lon))
            kotlin.math.hypot(seen.x - at.x, seen.y - at.y)
        }
    }

    private val thai get() = context.resources.configuration.locales[0].language == "th"

    private fun text(feature: org.maplibre.geojson.Feature, key: String): String? =
        if (feature.hasNonNullValueForProperty(key)) feature.getStringProperty(key).takeIf { it.isNotBlank() } else null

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
        looked = null
        following = false
        camera = null
        lookedAwayAt = SystemClock.elapsedRealtime()
        onLookAway?.invoke()
    }

    fun setInsets(left: Int, top: Int, bottom: Int = 0, right: Int = 0) {
        if (left == insetLeft && top == insetTop && bottom == insetBottom && right == insetCards) return
        insetLeft = left
        insetCards = right
        insetTop = top
        insetBottom = bottom
        framed = null
        render(session, fix)
        looked?.let(::show)
    }

    fun render(state: SessionState, position: LocationFix?) {
        session = state
        fix = position
        val loaded = style ?: return
        pace()
        showPlaces(loaded, state)
        RouteGeoJson.sources(state, pin).forEach { (id, json) -> set(loaded, id, json) }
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
            pose = RouteGeoJson.pose(state, position)
            place(loaded)
        }
    }

    private fun showPlaces(loaded: Style, state: SessionState) {
        val wanted = MapPlace.wanted(state, fix?.speedMps ?: 0f)
        if (compact || wanted == places) return
        places = wanted
        // Fuel is always wanted and is drawn by a layer of its own.
        (loaded.getLayer(MapStyle.PLACES_LAYER) as? SymbolLayer)?.setFilter(
            Expression.`in`(Expression.get("subclass"), Expression.literal((wanted - MapPlace.FUEL).map { it.subclass }.toTypedArray<Any>()))
        )
    }

    /** [afterMs]: when the next frame is wanted at the earliest, so that the refreshes between cost nothing. */
    private fun wake(afterMs: Long = 0L) {
        if (ticking || destroyed || style == null) return
        ticking = true
        Choreographer.getInstance().postFrameCallbackDelayed(onFrame, afterMs)
    }

    /**
     * One frame: the vehicle and the camera, moved by the same step. Frames are taken from every
     * nth refresh of the screen and not by a clock, so each stays up equally long.
     */
    private fun step(nanos: Long) {
        val loaded = style ?: return
        if (destroyed) return
        val refresh = runCatching { view.display?.refreshRate }.getOrNull() ?: 60f
        val steps = if (lowRam) 10 else pace?.steps ?: 20
        if (!frames.due(nanos, refresh, steps)) return wake()
        // The screen's clock stops while the phone sleeps, the positions' does not.
        val now = (nanos + SystemClock.elapsedRealtimeNanos() - System.nanoTime()) / 1_000_000
        FeatureGuard.run(FeatureGuard.Feature.MOTION) {
            val pose = smoother.frame(now)
            this.pose = pose
            // The driven part ends at the vehicle; less often, since it is hidden under it anyway.
            val along = smoother.alongM
            if (along != null && now - cutAt >= CUT_EVERY_MS) {
                cutAt = now
                RouteGeoJson.route(session, along).forEach { (id, json) -> set(loaded, id, json) }
            }
            val arrived = pose == null || follow(pose, frames.seconds, now)
            place(loaded)
            if (!smoother.settled || !arrived) wake(500L / steps) else frames.rest()
        }
    }

    /** The vehicle as [pose] has it, turned to suit the camera as it now is. */
    private fun place(loaded: Style) {
        val seen = map?.cameraPosition
        set(loaded, MapStyle.VEHICLE_SOURCE, RouteGeoJson.vehicle(pose, seen?.bearing ?: 0.0, seen?.tilt ?: 0.0))
    }

    /** Moves the following camera towards [pose]; true once it is where it should be. */
    private fun follow(pose: VehiclePose, seconds: Double, now: Long): Boolean {
        val ready = map ?: return true
        if (!following || session.phase == SessionPhase.PREVIEW || view.width == 0) return true
        val config = RouteSettings.current()
        val progress = session.progress.takeIf { session.guiding }
        val speed = progress?.speedMps ?: fix?.speedMps ?: 0f
        val scene = MapCamera.scene(session, speed)
        // A rough position is shown with more of the surroundings.
        val zoom = zoomOffset + if (config.autoZoom && progress == null && fix?.coarse == true) 15.0
            else MapCamera.zoom(scene, speed, progress?.takeIf { !it.offRoute }?.distanceToNextM, config.autoZoom)
        val tilt = if (threeD) MapCamera.tilt(scene, session.guiding) else 0.0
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
        fit(ready, bounds.build())
    }

    private fun fit(ready: MapLibreMap, bounds: LatLngBounds) {
        looked = null
        val pad = minOf(view.width, view.height) / 12
        @Suppress("DEPRECATION")
        ready.setPadding(0, 0, 0, 0)
        runCatching {
            // Asked flat: fitting a tilted or turned camera zooms far too wide.
            val camera = ready.getCameraForLatLngBounds(
                bounds, intArrayOf(maxOf(insetLeft, toolsLeft) + pad, insetTop + pad, maxOf(insetRight, insetCards) + pad, insetBottom + pad), 0.0, 0.0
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
        camera = null
        looked = point
        val ready = map ?: return
        val now = ready.cameraPosition
        // In the middle of what the cards leave free, and never further away than the user already is.
        val there = CameraUpdateFactory.newCameraPosition(CameraPosition.Builder(now)
            .target(LatLng(point.lat, point.lon)).zoom(maxOf(now.zoom, 15.0))
            .padding(insetLeft.toDouble(), insetTop.toDouble(), insetCards.toDouble(), insetBottom.toDouble()).build())
        // Gliding across town draws every street on the way, and then the ones asked for.
        if (Geo.distance(centre(ready), point) > GLIDE_ACROSS_M) ready.moveCamera(there) else ready.easeCamera(there, EASE_MS)
    }

    /** Which way the camera looks, for a compass. */
    val bearing: Float get() = map?.cameraPosition?.bearing?.toFloat() ?: 0f

    fun recenter() {
        looked = null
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
        frames.report()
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
        loaded.getSourceAs<GeoJsonSource>(id)?.let {
            // The vehicle in the same frame as the camera that follows it, not in one more frame after it.
            it.setOverrideSynchronousUpdate(id == MapStyle.VEHICLE_SOURCE)
            it.setGeoJson(json)
        }
    }

    private companion object {
        const val EASE_MS = 900
        const val HEAT_EVERY_MS = 15_000L
        const val GLIDE_ACROSS_M = 3_000.0
        const val TIMES = "ab-times"
        const val RESULTS = "ab-results"
        const val RECENTER_AFTER_MS = 10_000L
        const val CUT_EVERY_MS = 500L
        const val STYLE_CHECK_MS = 2_000L
        const val ZOOM_S = 0.6
    }
}
