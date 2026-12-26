package dev.autobridge.car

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
import androidx.car.app.navigation.NavigationManager
import androidx.car.app.navigation.NavigationManagerCallback
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.autobridge.R
import dev.autobridge.mirror.MirrorSurfaceOwnership
import dev.autobridge.navigation.NavRect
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
    private val navigationManager = carContext.getCarService(NavigationManager::class.java)
    private val texts = NativeTexts(carContext)
    private val scope = MainScope()
    private var watch: Job? = null
    private var speed: SpeedManager.Subscription? = null
    private var display: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var map: RouteMap? = null
    private var overlay: MapOverlayView? = null
    private var area: Rect? = null
    private var surfaceWidth = 0
    private var active = false
    private var announced = false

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
                                val next = "${state.phase}:${state.routes.size}"
                                if (next != template) {
                                    template = next
                                    invalidate()
                                }
                            }
                    }
                    launch { SpeedManager.speed.collect { overlay?.invalidate() } }
                    // A GPS gone quiet sends nothing; the service also does this while it runs.
                    launch {
                        while (true) {
                            delay(2_000L)
                            NativeNavigation.session.tick()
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
                endAnnouncement()
                scope.cancel()
            }
        })
    }

    private fun parked() = SafetyEnforcement.gateParked(ParkingStateStore.isParked)

    override fun onGetTemplate(): Template {
        val state = NativeNavigation.session.state.value
        announce(state.phase == SessionPhase.ACTIVE)
        val actions = ActionStrip.Builder()
            .addAction(icon(R.drawable.ic_car_home) { screenManager.popToRoot() })
        when (state.phase) {
            SessionPhase.IDLE -> if (RouteSettings.current().routingEnabled) {
                actions.addAction(titled(R.string.route_destinations) {
                    if (parked()) CarNavigation.open(screenManager, "CarDestinationsScreen") { CarDestinationsScreen(carContext) }
                    else toast(R.string.route_parked_only)
                })
            }
            SessionPhase.PREVIEW -> {
                actions.addAction(titled(R.string.route_start) { NativeNavigation.start() })
                if (state.routes.size > 1) actions.addAction(icon(R.drawable.ic_menu_navigation) {
                    if (parked()) {
                        NativeNavigation.session.select((state.selected + 1) % state.routes.size)
                        invalidate()
                    } else toast(R.string.route_parked_only)
                })
                actions.addAction(icon(R.drawable.ic_browser_close) { NativeNavigation.stop() })
            }
            else -> actions.addAction(titled(R.string.route_stop) { NativeNavigation.stop() })
        }
        val mapActions = ActionStrip.Builder()
            .addAction(Action.PAN)
            .addAction(icon(R.drawable.ic_browser_add) { map?.zoomBy(1.0) })
            .addAction(icon(R.drawable.ic_browser_remove) { map?.zoomBy(-1.0) })
            .addAction(icon(R.drawable.ic_menu_navigation) { map?.recenter() })
        return NavigationTemplate.Builder()
            .setActionStrip(actions.build())
            .setMapActionStrip(mapActions.build())
            .build()
    }

    private fun icon(res: Int, onClick: () -> Unit) =
        Action.Builder().setIcon(CarIcons.of(carContext, res)).setOnClickListener(onClick).build()

    private fun titled(res: Int, onClick: () -> Unit) =
        Action.Builder().setTitle(carContext.getString(res)).setOnClickListener(onClick).build()

    private fun toast(res: Int) = CarToast.makeText(carContext, carContext.getString(res), CarToast.LENGTH_LONG).show()

    /** Tells the car this app is the one navigating, so another navigation app steps aside. */
    private fun announce(guiding: Boolean) {
        if (guiding == announced) return
        if (!guiding) return endAnnouncement()
        runCatching {
            navigationManager.setNavigationManagerCallback(object : NavigationManagerCallback {
                override fun onStopNavigation() {
                    announced = false
                    NativeNavigation.stop()
                }
            })
            navigationManager.navigationStarted()
            announced = true
        }.onFailure { Log.w(TAG, "cannot announce navigation", it) }
    }

    private fun endAnnouncement() {
        if (!announced) return
        announced = false
        runCatching {
            navigationManager.navigationEnded()
            navigationManager.clearNavigationManagerCallback()
        }
    }

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        val surface = surfaceContainer.surface ?: return
        release()
        show(surface, surfaceContainer.width, surfaceContainer.height, surfaceContainer.dpi)
    }

    private fun show(surface: Surface, width: Int, height: Int, dpi: Int) {
        if (width <= 0 || height <= 0 || !surface.isValid) return
        runCatching {
            val virtual = carContext.getSystemService(DisplayManager::class.java).createVirtualDisplay(
                "AutoBridgeMap", width, height, if (dpi > 0) dpi else 160, surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            )
            display = virtual
            surfaceWidth = width
            val window = Presentation(carContext, virtual.display)
            val routeMap = RouteMap(window.context)
            val over = MapOverlayView(window.context)
            window.setContentView(FrameLayout(window.context).apply {
                addView(routeMap.view, FrameLayout.LayoutParams(-1, -1))
                addView(over, FrameLayout.LayoutParams(-1, -1))
            })
            window.show()
            presentation = window
            map = routeMap
            overlay = over
            refresh()
        }.onFailure {
            Log.w(TAG, "cannot show the map", it)
            release()
            toast(R.string.route_map_failed)
        }
    }

    private fun refresh() {
        val routeMap = map ?: return
        val over = overlay ?: return
        val state = NativeNavigation.session.state.value
        val fix = LocationFeed.fix.value
        val visible = area
        val safe = visible?.let { NavRect(it.left, it.top, it.width(), it.height()) }
        over.safeArea = safe
        over.status = RouteStatus.line(carContext, texts, state, fix != null)
        over.invalidate()
        routeMap.applyStyle(HomeDashboardLook.current().palette)
        val card = over.cardWidth(surfaceWidth)
        routeMap.setInsets((safe?.left ?: 0) + card, safe?.top ?: 0)
        routeMap.render(state, fix)
    }

    private fun release() {
        map?.destroy()
        map = null
        overlay = null
        runCatching { presentation?.dismiss() }
        presentation = null
        runCatching { display?.release() }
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
