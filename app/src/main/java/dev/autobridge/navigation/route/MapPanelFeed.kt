package dev.autobridge.navigation.route

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.diagnostics.FeatureGuard
import dev.autobridge.navigation.NavMap
import dev.autobridge.settings.AppearanceStore
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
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
    private val size = MutableStateFlow(0 to 0)
    private val _changes = MutableStateFlow(0)
    override val changes: Flow<*> = _changes
    override val attribution = MapStyle.ATTRIBUTION

    @Volatile private var latest: Bitmap? = null
    private var locating = false
    private var drawn: String? = null

    init {
        scope.launch {
            combine(size, RouteSettings.config, NativeNavigation.session.state, LocationFeed.fix, AppearanceStore.spec) {
                    wanted, config, state, fix, _ -> Frame(wanted, config, state, fix)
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
                delay(MIN_GAP_MS)
            }
        }
    }

    private data class Frame(val size: Pair<Int, Int>, val config: RouteConfig, val state: SessionState, val fix: LocationFix?)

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
        val at = RouteGeoJson.vehicle(frame.state, frame.fix) ?: return
        if (width <= 0 || height <= 0) return
        val route = frame.state.route
        val zoom = if (screenDensity == null) PANEL_ZOOM else zoomFor(frame.fix?.speedMps ?: 0f, frame.config.autoZoom)
        // About ten metres: standing still draws nothing.
        val key = "$width:$height:${frame.state.phase}:${System.identityHashCode(route)}:" +
            "%.4f:%.4f:$zoom:${frame.config.perspective}:${HomeDashboardLook.current().palette.hashCode()}".format(at.lat, at.lon)
        if (key == drawn) return
        val tiles = MapSource.of(at)
        val density = screenDensity?.invoke() ?: app.resources.displayMetrics.density
        val style = JSONObject(MapStyle.build(HomeDashboardLook.current().palette, tiles.tiles, tiles.glyphs))
        val sources = style.getJSONObject("sources")
        RouteGeoJson.sources(frame.state, frame.fix).forEach { (id, data) -> sources.getJSONObject(id).put("data", JSONObject(data)) }
        val camera = CameraPosition.Builder().target(LatLng(at.lat, at.lon)).zoom(zoom)
        val heading = frame.state.progress?.bearingDeg ?: frame.fix?.bearingDeg?.takeIf { (frame.fix.speedMps ?: 0f) >= 1.5f }
        camera.bearing(if (frame.config.headingUp) heading?.toDouble() ?: 0.0 else 0.0)
        // Tilted like the main map; buildings stay flat, which a picture this small reads better.
        camera.tilt(if (frame.config.perspective && frame.state.guiding) 45.0 else 0.0)
        val picture = runCatching {
            MapLibre.getInstance(app)
            val options = MapSnapshotter.Options((width / density).toInt().coerceAtLeast(1), (height / density).toInt().coerceAtLeast(1))
                .withPixelRatio(density)
                .withStyleJson(style.toString())
                .withCameraPosition(camera.build())
            options.showLogo = false
            options.showAttribution = false
            snapshot(MapSnapshotter(app, options))
        }.getOrElse {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w("AutoBridgeRoute", "cannot draw the map panel", it)
            null
        } ?: return
        drawn = key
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
        /** Wider at speed, as the full-screen map is. */
        fun zoomFor(speedMps: Float, auto: Boolean): Double = when {
            !auto -> 16.0
            speedMps > 22 -> 14.0
            speedMps > 12 -> 15.0
            else -> 16.0
        }

        private const val PANEL_ZOOM = 15.0
        private const val MIN_GAP_MS = 3_000L
        private const val DRAW_LIMIT_MS = 15_000L
    }
}
