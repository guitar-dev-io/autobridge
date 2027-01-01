package dev.autobridge.car

import androidx.car.app.versioning.CarAppApiLevels
import android.app.Presentation
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.util.Log
import android.view.Surface
import android.widget.FrameLayout
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.autobridge.R
import dev.autobridge.diagnostics.FeatureGuard
import dev.autobridge.display.CarSurfaceCanvas
import dev.autobridge.mirror.MirrorSurfaceOwnership
import dev.autobridge.navigation.NavRect
import dev.autobridge.navigation.route.Destination
import dev.autobridge.navigation.NavSettings
import dev.autobridge.navigation.Navigation
import dev.autobridge.navigation.route.LocationFeed
import dev.autobridge.navigation.route.MapOverlayView
import dev.autobridge.navigation.route.NativeNavigation
import dev.autobridge.navigation.route.NativeTexts
import dev.autobridge.navigation.route.RouteMap
import dev.autobridge.navigation.route.RouteSettings
import dev.autobridge.navigation.route.RouteStatus
import dev.autobridge.navigation.route.SessionPhase
import dev.autobridge.navigation.route.TripEnergy
import dev.autobridge.safety.ParkingStateStore
import dev.autobridge.safety.SafetyEnforcement
import dev.autobridge.settings.AppearanceStore
import dev.autobridge.speed.SpeedManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The map on the car screen: position alone, position with another app's turn card, or this app's
 * own route. MapLibre renders in a window on a virtual display whose output is the car surface.
 * Choosing a destination or between routes follows the same parked rule as the other screens.
 */
class CarMapScreen(carContext: CarContext) : Screen(carContext), SurfaceCallback {
    private val appManager = carContext.getCarService(AppManager::class.java)
    private val texts = NativeTexts(carContext)
    private val scope = MainScope()
    private var watch: Job? = null
    private var speed: SpeedManager.Subscription? = null
    private var display: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var map: RouteMap? = null
    private var overlay: MapOverlayView? = null
    private var area: Rect? = null
    private var stable: Rect? = null
    private var surfaceWidth = 0
    private var active = false

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                active = true
                MirrorSurfaceOwnership.claim(this@CarMapScreen)
                appManager.setSurfaceCallback(this@CarMapScreen)
                LocationFeed.acquire(carContext)
                speed = SpeedManager.acquire(carContext)
                watch = scope.launch {
                    launch {
                        var template = ""
                        combine(NativeNavigation.session.state, LocationFeed.fix, Navigation.state,
                            AppearanceStore.spec, RouteSettings.config) { state, _, _, _, _ -> state }
                            .collect { state ->
                                refresh()
                                val next = "${state.phase}:${state.routes.size}:${RouteSettings.current().hideZoom}:${RouteSettings.current().voice}:${map?.following}:" +
                                    NativeNavigation.interrupted.value.hashCode()
                                if (next != template) {
                                    template = next
                                    invalidate()
                                }
                            }
                    }
                    // A place sent from the phone while this screen is up.
                    launch { NativeNavigation.interrupted.collect { invalidate() } }
                    launch { SpeedManager.speed.collect { overlay?.invalidate() } }
                    // A GPS gone quiet sends nothing; the service also does this while it runs.
                    launch {
                        while (true) {
                            delay(2_000L)
                            NativeNavigation.session.tick()
                            // Location switched off or on sends no position to redraw by.
                            val line = RouteStatus.line(carContext, texts, NativeNavigation.session.state.value, LocationFeed.fix.value)
                            if (overlay != null && line != overlay?.status) refresh()
                        }
                    }
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                active = false
                watch?.cancel()
                speed?.close()
                speed = null
                release()
                LocationFeed.release(carContext)
                if (MirrorSurfaceOwnership.release(this@CarMapScreen)) appManager.setSurfaceCallback(null)
            }

            override fun onDestroy(owner: LifecycleOwner) {
                scope.cancel()
            }
        })
    }

    private fun parked() = SafetyEnforcement.gateParked(ParkingStateStore.isParked)

    override fun onGetTemplate(): Template {
        val state = NativeNavigation.session.state.value
        val actions = ActionStrip.Builder()
            .addAction(icon(R.drawable.ic_car_home) { screenManager.popToRoot() })
        // Not while choosing between routes: that strip is full, and the picture is the whole route.
        if (state.phase != SessionPhase.PREVIEW) actions.addAction(icon(R.drawable.ic_menu_layers, keep = true) {
            screenManager.push(CarMapOptionsScreen(carContext, LocationFeed.fix.value?.point))
        })
        when (state.phase) {
            SessionPhase.IDLE -> if (RouteSettings.current().routingEnabled) {
                if (NativeNavigation.interrupted.value != null) actions.addAction(titled(
                    if (NativeNavigation.interrupted.value?.sent == true) R.string.route_go_sent else R.string.route_resume
                ) {
                    scope.launch { if (!NativeNavigation.resume()) toast(R.string.route_no_position) }
                })
                actions.addAction(titled(R.string.route_search_short) {
                    if (parked()) CarNavigation.open(screenManager, "CarDestinationsScreen") { CarDestinationsScreen(carContext) }
                    else toast(R.string.route_parked_only)
                })
            }
            SessionPhase.PREVIEW -> {
                actions.addAction(titled(R.string.route_start) { NativeNavigation.start() })
                if (state.routes.size > 1) actions.addAction(titled(R.string.route_next_option) {
                    if (parked()) {
                        NativeNavigation.session.select((state.selected + 1) % state.routes.size)
                        invalidate()
                    } else toast(R.string.route_parked_only)
                })
                // Kept on screen with the others, or Start would move under the finger when it came back.
                actions.addAction(icon(R.drawable.ic_browser_close, keep = true) { NativeNavigation.stop() })
            }
            else -> actions.addAction(icon(if (RouteSettings.current().voice) R.drawable.ic_tile_sound else R.drawable.ic_voice_off) {
                RouteSettings.update(carContext) { it.copy(voice = !it.voice) }
                toast(if (RouteSettings.current().voice) R.string.route_voice_on else R.string.route_voice_off)
            }).addAction(titled(R.string.route_stop) { NativeNavigation.stop() })
        }
        val mapActions = ActionStrip.Builder()
            .addAction(Action.PAN)
            .apply {
                if (RouteSettings.current().hideZoom) return@apply
                addAction(icon(R.drawable.ic_browser_add) { map?.zoomBy(1.0) })
                addAction(icon(R.drawable.ic_browser_remove) { map?.zoomBy(-1.0) })
            }
            // Always there: the way back to the vehicle after looking around, and the whole route before.
            .addAction(icon(if (map?.following != false && state.phase == SessionPhase.ACTIVE) R.drawable.ic_route_whole else R.drawable.ic_menu_navigation, keep = true) {
                map?.let {
                    if (it.following && NativeNavigation.session.state.value.phase == SessionPhase.ACTIVE) it.overview()
                    else it.recenter()
                    invalidate()
                }
            })
        return NavigationTemplate.Builder()
            .setActionStrip(actions.build())
            .setMapActionStrip(mapActions.build())
            .build()
    }

    private fun icon(res: Int, keep: Boolean = false, onClick: () -> Unit) =
        Action.Builder().setIcon(CarIcons.of(carContext, res)).setOnClickListener(onClick)
            .apply { if (keep) persist() }.build()

    /** What to do next stays on screen: the host fades the rest of the strip away after a while. */
    private fun titled(res: Int, onClick: () -> Unit) =
        Action.Builder().setTitle(carContext.getString(res)).setOnClickListener(onClick)
            .apply { persist() }.build()

    private fun Action.Builder.persist() {
        if (carContext.carAppApiLevel >= CarAppApiLevels.LEVEL_5) setFlags(Action.FLAG_IS_PERSISTENT)
    }

    private fun toast(res: Int) = CarToast.makeText(carContext, carContext.getString(res), CarToast.LENGTH_LONG).show()

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        val surface = surfaceContainer.surface ?: return
        release()
        show(surface, surfaceContainer.width, surfaceContainer.height, surfaceContainer.dpi)
    }

    private fun show(surface: Surface, width: Int, height: Int, dpi: Int) {
        if (width <= 0 || height <= 0 || !surface.isValid) return
        CarSurfaceCanvas.cancelDeferred()
        runCatching {
            val virtual = carContext.getSystemService(DisplayManager::class.java).createVirtualDisplay(
                "AutoBridgeMap", width, height, if (dpi > 0) dpi else 160, surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            )
            display = virtual
            surfaceWidth = width
            val window = Presentation(carContext, virtual.display)
            // Without the map the turns are still shown: guidance does not depend on the picture.
            val routeMap = FeatureGuard.run(FeatureGuard.Feature.MAP) { RouteMap(window.context, car = true) }
            val over = MapOverlayView(window.context)
            window.setContentView(FrameLayout(window.context).apply {
                setBackgroundColor(HomeDashboardLook.current().palette.background)
                routeMap?.let { addView(it.view, FrameLayout.LayoutParams(-1, -1)) }
                addView(over, FrameLayout.LayoutParams(-1, -1))
            })
            window.show()
            presentation = window
            map = routeMap
            routeMap?.onLookAway = { invalidate() }
            overlay = over
            refresh()
            if (routeMap == null) toast(R.string.route_map_failed)
        }.onFailure {
            Log.w(TAG, "cannot show the map", it)
            release()
            toast(R.string.route_map_failed)
        }
    }

    private fun refresh() {
        val over = overlay ?: return
        val state = NativeNavigation.session.state.value
        val fix = LocationFeed.fix.value
        val right = RouteSettings.current().driverRight
        // On the right the card has to stay clear of the car's own buttons, not only of its bars.
        val visible = if (right) stable ?: area else area
        val safe = visible?.let { NavRect(it.left, it.top, it.width(), it.height()) }
        over.safeArea = safe
        over.status = RouteStatus.line(carContext, texts, state, fix)
        over.waiting = state.route?.takeIf { state.phase == SessionPhase.ACTIVE && state.gpsLost }?.let {
            // What was left when GPS went quiet, or the whole route when it never came.
            val seconds = state.progress?.remainingSec ?: it.durationSec
            val metres = state.progress?.remainingM ?: it.distanceM
            state.destination?.label.orEmpty().substringBefore(", ") to "${texts.duration(seconds)} \u00b7 ${texts.distance(metres)}"
        }
        over.cardRight = right
        over.energy = FeatureGuard.run(FeatureGuard.Feature.ENERGY) { TripEnergy.line(carContext, state) }
        over.invalidate()
        val routeMap = map ?: return
        routeMap.applyStyle(HomeDashboardLook.current().palette)
        val aside = over.aside(surfaceWidth)
        // The vehicle stays in the middle of an upright screen; only a whole route keeps clear of the buttons.
        val beside = if (over.upright && safe != null) safe.left to (surfaceWidth - safe.right).coerceAtLeast(0) else 0 to 0
        routeMap.toolsLeft = beside.first
        routeMap.insetRight = beside.second
        val top = over.cameraTop(surfaceWidth)
        if (over.upright) routeMap.setInsets(0, top)
        else if (right) routeMap.setInsets(safe?.left ?: 0, top, right = aside + (surfaceWidth - (safe?.right ?: surfaceWidth)).coerceAtLeast(0))
        else routeMap.setInsets((safe?.left ?: 0) + aside, top)
        routeMap.render(state, fix)
    }

    private fun release() {
        map?.destroy()
        map = null
        overlay = null
        runCatching { presentation?.dismiss() }
        presentation = null
        display?.let {
            runCatching { it.release() }
            CarSurfaceCanvas.producerReleased()
        }
        display = null
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        if (MirrorSurfaceOwnership.isOwner(this)) release()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        area = Rect(visibleArea)
        refresh()
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        stable = Rect(stableArea).takeIf { it.width() > 0 && it.height() > 0 }
        if (RouteSettings.current().driverRight) refresh()
    }

    /** A tap picks the route under it, or with no route offers to go to that spot. */
    override fun onClick(x: Float, y: Float) {
        val phase = NativeNavigation.session.state.value.phase
        if (phase == SessionPhase.PREVIEW && parked()) map?.pickRouteAt(x, y)
        if (phase != SessionPhase.IDLE) return
        if (!RouteSettings.current().routingEnabled) return
        if (!parked()) return toast(R.string.route_parked_only)
        // A place the map shows, by its name; anywhere else, a pin.
        map?.placeAt(x, y)?.let { return screenManager.push(CarPlaceScreen(carContext, it.destination(carContext), lookUp = true, named = true)) }
        val point = map?.pointAt(x, y) ?: return
        val name = carContext.getString(R.string.route_dropped_pin)
        val label = "$name, %.5f, %.5f".format(java.util.Locale.US, point.lat, point.lon)
        screenManager.push(CarPlaceScreen(carContext, Destination(point, label), lookUp = true))
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        map?.scrollBy(distanceX, distanceY)
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        // Steps of a zoom level: a factor of two is one level.
        if (scaleFactor > 0f) map?.zoomBy(Math.log(scaleFactor.toDouble()) / Math.log(2.0))
    }

    private companion object {
        const val TAG = "AutoBridgeRoute"
    }
}
