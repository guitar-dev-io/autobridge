package dev.autobridge.car

import android.graphics.Rect
import android.view.Surface
import androidx.car.app.AppManager
import androidx.car.app.CarContext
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
import dev.autobridge.display.CarSurfaceCanvas
import dev.autobridge.mirror.MirrorSurfaceOwnership
import dev.autobridge.navigation.NavRect
import dev.autobridge.navigation.NavSettings
import dev.autobridge.navigation.NavVariant
import dev.autobridge.navigation.NavWidgetRenderer
import dev.autobridge.navigation.Navigation
import dev.autobridge.navigation.NavigationAccess
import dev.autobridge.navigation.NavigationWidget
import dev.autobridge.settings.AppearanceStore
import dev.autobridge.speed.SpeedManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The navigation widget on the whole car screen: the guidance card, or the cockpit (HUD) view with
 * the speed. Read-only, like the gauges, so it takes no parked-only lease and changes no driving
 * restriction. Redraws when something it shows changes, never on a timer.
 */
class CarNavWidgetScreen(carContext: CarContext) : Screen(carContext), SurfaceCallback {
    private val appManager = carContext.getCarService(AppManager::class.java)
    private val renderer by lazy { NavWidgetRenderer(carContext) }
    private val scope = MainScope()
    private var watch: Job? = null
    private var speed: SpeedManager.Subscription? = null
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private var dpi = 0
    private var visibleArea: Rect? = null
    private var variant = NavVariant.DUO
    private var active = false

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                active = true
                MirrorSurfaceOwnership.claim(this@CarNavWidgetScreen)
                appManager.setSurfaceCallback(this@CarNavWidgetScreen)
                NavigationAccess.refresh(carContext)
                speed = SpeedManager.acquire(carContext)
                watch = scope.launch {
                    combine(Navigation.state, NavSettings.config, AppearanceStore.spec, SpeedManager.speed) { _, _, _, _ -> }
                        .collect { draw() }
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                active = false
                watch?.cancel()
                speed?.close()
                speed = null
                releaseSurface()
                if (MirrorSurfaceOwnership.release(this@CarNavWidgetScreen)) appManager.setSurfaceCallback(null)
            }

            override fun onDestroy(owner: LifecycleOwner) = scope.cancel()
        })
    }

    override fun onGetTemplate(): Template = NavigationTemplate.Builder()
        .setActionStrip(
            ActionStrip.Builder()
                .addAction(action(R.drawable.ic_car_home) { screenManager.popToRoot() })
                .addAction(action(R.drawable.ic_tile_gauge) {
                    variant = if (variant == NavVariant.DUO) NavVariant.COCKPIT else NavVariant.DUO
                    draw()
                })
                .build()
        )
        .build()

    private fun action(icon: Int, onClick: () -> Unit) =
        Action.Builder().setIcon(CarIcons.of(carContext, icon)).setOnClickListener(onClick).build()

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        val next = surfaceContainer.surface ?: return
        if (next !== surface) releaseSurface()
        surface = next
        width = surfaceContainer.width
        height = surfaceContainer.height
        dpi = surfaceContainer.dpi
        draw()
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        if (MirrorSurfaceOwnership.isOwner(this)) releaseSurface()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        this.visibleArea = Rect(visibleArea)
        draw()
    }

    private fun releaseSurface() {
        surface?.let { runCatching { it.release() } }
        surface = null
    }

    private fun draw() {
        val target = surface ?: return
        if (!active || !MirrorSurfaceOwnership.isOwner(this) || !target.isValid || width <= 0 || height <= 0) return
        val density = (if (dpi > 0) dpi else 160) / 160f
        val area = visibleArea?.takeIf { it.width() > width / 2 && it.height() > height / 2 } ?: Rect(0, 0, width, height)
        val look = HomeDashboardLook.current()
        CarSurfaceCanvas.draw(carContext, target) { canvas ->
            canvas.drawColor(look.background)
            renderer.draw(
                canvas, NavRect(area.left, area.top, area.width(), area.height()), Navigation.state.value,
                NavSettings.current(), NavigationWidget.theme(look), density, variant, NavigationWidget.speedKmh()
            )
        }
    }
}
