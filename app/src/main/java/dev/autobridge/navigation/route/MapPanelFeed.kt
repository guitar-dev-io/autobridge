package dev.autobridge.navigation.route

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.diagnostics.FeatureGuard
import dev.autobridge.navigation.NavMap
import dev.autobridge.settings.AppearanceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.snapshotter.MapSnapshotter
import kotlin.coroutines.resume

/**
 * Pictures of the map for Duo Screen's panel, redrawn when the vehicle has moved and no more than
 * once every few seconds. It costs nothing while the Duo Screen map is switched off.
 */
internal class MapPanelFeed(
    context: Context,
    /**
     * The density of the screen the picture is for, when it is drawn there as large as a map of its
     * own: names and roads are then sized for that screen, and the map widens with speed. Null for
     * a small panel, which keeps the phone's density and one zoom.
     */
    private val screenDensity: (() -> Float)? = null,
    /** Which switch the picture's user is behind: Duo Screen's panel, or the floating map. */
    private val enabled: (RouteConfig) -> Boolean = { it.mapEnabled && it.duoMap }
) : NavMap.Feed {
    private val app = context.applicationContext
    private val scope = MainScope()
    private val lowRam = context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true
    private val size = MutableStateFlow(0 to 0)
    private val _changes = MutableStateFlow(0)
    override val changes: Flow<*> = _changes
    override val attribution = MapStyle.ATTRIBUTION

    @Volatile private var latest: Bitmap? = null
    private var locating = false

    /** The whole route instead of the vehicle's surroundings; only the large map offers it. */
    val overview = MutableStateFlow(false)

    /** Free space the cards over the picture leave, in pixels: left, top, right, bottom. */
    @Volatile var insets = FloatArray(4)

    /** Which way is up in [picture], in degrees from north, and whether it is the whole route. */
    @Volatile var shown = Shown(0f, false)
        private set

    data class Shown(val bearing: Float, val overview: Boolean)

    private var drawn: String? = null

    init {
        scope.launch {
            combine(size, RouteSettings.config, NativeNavigation.session.state, LocationFeed.fix, AppearanceStore.spec) {
                    wanted, config, state, fix, _ -> Frame(wanted, config, state, fix)
            }.combine(overview) { frame, whole ->
                frame.copy(overview = frame.state.phase == SessionPhase.PREVIEW || whole && frame.state.guiding)
            // Conflated, not "latest": a position a second must not cancel a picture half drawn.
            }.conflate().collect { frame ->
                val on = enabled(frame.config) && frame.size.first > 0 && FeatureGuard.on(FeatureGuard.Feature.MAP)
                locate(on)
                if (!on) {
                    if (latest != null) publish(null)
                    drawn = null
                    return@collect
                }
                // A server that never answers must not stop every later picture.
                withTimeoutOrNull(DRAW_LIMIT_MS) { draw(frame) }
                // Closer together at a junction, where ten seconds decide.
                delay(if (screenDensity != null && MapCamera.scene(frame.state, frame.fix?.speedMps ?: 0f) == MapScene.JUNCTION) JUNCTION_GAP_MS else MIN_GAP_MS)
            }
        }
    }

    private data class Frame(val size: Pair<Int, Int>, val config: RouteConfig, val state: SessionState, val fix: LocationFix?,
        val overview: Boolean = false)

    override fun picture(width: Int, height: Int): Bitmap? {
        size.value = width to height
        return latest
    }

    private fun locate(wanted: Boolean) {
        if (wanted == locating) return
        locating = wanted
        if (wanted) LocationFeed.acquire(app) else LocationFeed.release(app)
    }

    private suspend fun draw(frame: Frame) {
        val (width, height) = frame.size
        val route = frame.state.route
        val large = screenDensity != null
        val whole = large && frame.overview && route != null
        val at = RouteGeoJson.vehicle(frame.state, frame.fix) ?: route?.points?.first()?.takeIf { whole } ?: return
        if (width <= 0 || height <= 0) return
        val density = screenDensity?.invoke() ?: app.resources.displayMetrics.density
        val speed = frame.fix?.speedMps ?: 0f
        val scene = MapCamera.scene(frame.state, speed)
        val framed = if (!whole) null else {
            // On the way, what is left of it; the part already driven would only make it smaller.
            val progress = frame.state.progress?.takeIf { frame.state.guiding && !it.offRoute }
            val ways = if (progress == null) frame.state.routes.flatMap { it.points }
                else listOf(progress.position) + route!!.points.drop(progress.segment + 1)
            val points = ways + listOfNotNull(frame.state.destination?.point)
            val (left, top, right, bottom) = insets.map { it / density + FRAME_DP }
            MapCamera.fit(points, width / density.toDouble(), height / density.toDouble(),
                left.toDouble(), top.toDouble(), right.toDouble(), bottom.toDouble())
        }
        val zoom = framed?.zoom ?: if (large) zoomFor(scene, speed, frame.state.progress?.distanceToNextM, frame.config.autoZoom) else PANEL_ZOOM
        val palette = HomeDashboardLook.current().palette
        // About ten metres: standing still draws nothing.
        val key = "$width:$height:${frame.state.phase}:${frame.state.selected}:${System.identityHashCode(route)}:$whole:${insets.toList()}:" +
            "%.4f:%.4f:$zoom:${frame.config.perspective}:${frame.config.marker}:${palette.hashCode()}".format(at.lat, at.lon)
        if (key == drawn) return
        val tiles = MapSource.of(framed?.centre ?: at)
        val raised = large && !whole && frame.config.perspective && frame.state.guiding && !lowRam
        val bearing = if (whole || !frame.config.headingUp) 0f else RouteGeoJson.heading(frame.state, frame.fix) ?: 0f
        // Less than the main map: a still picture cannot show what is over the horizon as it nears.
        val tilt = if (!whole && frame.config.perspective && frame.state.guiding) 45.0 else 0.0
        // Written and read back for every picture, so away from the thread that draws the screens.
        val style = withContext(Dispatchers.Default) {
            val style = JSONObject(MapStyle.build(palette, tiles.tiles, tiles.glyphs, raised, arrow = true,
                standing = RouteSettings.current().marker != VehicleMarker.ARROW,
                places = if (large) MapPlace.wanted(frame.state, speed) else emptySet()))
            val sources = style.getJSONObject("sources")
            RouteGeoJson.picture(frame.state, frame.fix, at.takeIf { !whole }, bearing.toDouble(), tilt)
                .forEach { (id, data) -> sources.getJSONObject(id).put("data", JSONObject(data)) }
            style.toString()
        }
        val camera = CameraPosition.Builder().target((framed?.centre ?: at).let { LatLng(it.lat, it.lon) }).zoom(zoom)
        camera.bearing(bearing.toDouble())
        camera.tilt(tilt)
        val picture = runCatching {
            MapLibre.getInstance(app)
            val options = MapSnapshotter.Options((width / density).toInt().coerceAtLeast(1), (height / density).toInt().coerceAtLeast(1))
                .withPixelRatio(density)
                .withStyleJson(style)
                .withCameraPosition(camera.build())
            options.showLogo = false
            options.showAttribution = false
            val snapshotter = MapSnapshotter(app, options)
            // Not through a style builder: with a JSON style it adds them before the snapshotter exists, and fails.
            MapIcons.pictures(palette, density, if (large) 44 else 30).forEach { (name, icon) -> snapshotter.addImage(name, icon, false) }
            snapshot(snapshotter)
        }.getOrElse {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w("AutoBridgeRoute", "cannot draw the map panel", it)
            null
        } ?: return
        drawn = key
        shown = Shown(bearing, whole)
        publish(picture)
    }

    private suspend fun snapshot(snapshotter: MapSnapshotter): Bitmap? = suspendCancellableCoroutine { waiting ->
        waiting.invokeOnCancellation { snapshotter.cancel() }
        snapshotter.start(
            { snapshot -> if (waiting.isActive) waiting.resume(snapshot.bitmap) },
            { error ->
                Log.w("AutoBridgeRoute", "map panel: $error")
                if (waiting.isActive) waiting.resume(null)
            }
        )
    }

    // The old picture is left to the collector: the compositor's thread may still be drawing it.
    private fun publish(picture: Bitmap?) {
        latest = picture
        _changes.value++
    }

    override fun close() {
        locate(false)
        scope.cancel()
        latest = null
    }

    internal companion object {
        /** The full-screen map's, a little wider: this one shows less of the way. */
        fun zoomFor(scene: MapScene, speedMps: Float, distanceToNextM: Double?, auto: Boolean): Double =
            MapCamera.zoom(scene, speedMps, distanceToNextM, auto) - if (auto) 0.5 else 0.0

        private const val JUNCTION_GAP_MS = 1_200L
        private const val FRAME_DP = 28f
        private const val PANEL_ZOOM = 15.0
        private const val MIN_GAP_MS = 3_000L
        private const val DRAW_LIMIT_MS = 15_000L
    }
}
