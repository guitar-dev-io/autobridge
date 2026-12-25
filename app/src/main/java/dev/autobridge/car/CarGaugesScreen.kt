package dev.autobridge.car

import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.Surface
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
import dev.autobridge.display.CarSurfaceCanvas
import dev.autobridge.logging.StructuredLog
import dev.autobridge.mirror.MirrorSurfaceOwnership
import dev.autobridge.obd.GaugeLabels
import dev.autobridge.obd.ObdSettings
import dev.autobridge.obd.PhoneCompass

/**
 * The car's live gauges: engine and drive readings from the OBD2 adapter, drawn on the template
 * surface. Tapping the surface (or the page button) turns the page; the palette
 * button goes through the gauge styles.
 *
 * These are read-only numbers a driver glances at, like the speedometer, so they are not parked-only
 * and the screen does not take a vehicle-state lease: moving does not close it. The adapter is
 * chosen and the Bluetooth permission granted on the phone; this screen only starts the connection
 * and shows what it finds, or says what is missing.
 */
class CarGaugesScreen(carContext: CarContext) : Screen(carContext), SurfaceCallback {
    private val appManager = carContext.getCarService(AppManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val gauges = LiveGauges(carContext)

    private var surface: Surface? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var surfaceDpi = 0
    private var stableArea: Rect? = null
    private var visibleArea: Rect? = null
    private var page = 0
    private var active = false

    private val frame = object : Runnable {
        override fun run() {
            if (!active) return
            draw()
            handler.postDelayed(this, FRAME_MS)
        }
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                active = true
                MirrorSurfaceOwnership.claim(this@CarGaugesScreen)
                appManager.setSurfaceCallback(this@CarGaugesScreen)
                gauges.connect()
                PhoneCompass.start(carContext, this@CarGaugesScreen)
                handler.post(frame)
            }

            override fun onStop(owner: LifecycleOwner) {
                active = false
                PhoneCompass.stop(this@CarGaugesScreen)
                handler.removeCallbacksAndMessages(null)
                releaseSurface()
                if (MirrorSurfaceOwnership.release(this@CarGaugesScreen)) appManager.setSurfaceCallback(null)
            }
        })
    }

    override fun onGetTemplate(): Template =
        // A NavigationTemplate needs a non-empty action strip, with icon-only actions: no titles,
        // and never Action.APP_ICON (see CarBrowserScreen for what that does to the host).
        NavigationTemplate.Builder()
            .setActionStrip(
                ActionStrip.Builder()
                    .addAction(
                        Action.Builder()
                            .setIcon(CarIcons.of(carContext, R.drawable.ic_car_home))
                            .setOnClickListener { screenManager.popToRoot() }
                            .build()
                    )
                    .addAction(
                        Action.Builder()
                            .setIcon(CarIcons.of(carContext, R.drawable.ic_browser_chevron_right))
                            .setOnClickListener { nextPage() }
                            .build()
                    )
                    .addAction(
                        Action.Builder()
                            .setIcon(CarIcons.of(carContext, R.drawable.ic_menu_palette))
                            .setOnClickListener { nextStyle() }
                            .build()
                    )
                    .addAction(
                        Action.Builder()
                            .setIcon(CarIcons.of(carContext, R.drawable.ic_browser_warning))
                            .setOnClickListener { screenManager.push(CarDtcScreen(carContext)) }
                            .build()
                    )
                    .build()
            )
            .build()

    private fun nextPage() {
        page = (page + 1) % ObdSettings.pages(carContext).size
        draw()
    }

    /** Saved, so the phone's preview and the next drive show the style picked here. */
    private fun nextStyle() {
        val style = ObdSettings.style(carContext).next()
        ObdSettings.setStyle(carContext, style)
        CarToast.makeText(carContext, GaugeLabels.text(carContext, style.dial), CarToast.LENGTH_SHORT).show()
        draw()
    }

    // --- Surface ---

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        val next = surfaceContainer.surface ?: return
        if (next !== surface) releaseSurface()
        surface = next
        surfaceWidth = surfaceContainer.width
        surfaceHeight = surfaceContainer.height
        surfaceDpi = surfaceContainer.dpi
        StructuredLog.i(TAG, "surface ${surfaceWidth}x$surfaceHeight dpi=$surfaceDpi")
        draw()
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        if (!MirrorSurfaceOwnership.isOwner(this)) return
        releaseSurface()
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        this.stableArea = Rect(stableArea)
        draw()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        this.visibleArea = Rect(visibleArea)
        draw()
    }

    override fun onClick(x: Float, y: Float) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        nextPage()
    }

    private fun releaseSurface() {
        surface?.let { runCatching { it.release() } }
        surface = null
    }

    /**
     * The host's stable area, else its visible area, else the whole surface, and never closer than
     * [EDGE_DP] to the edge of the screen: some hosts report the full surface.
     */
    private fun safeArea(density: Float): RectF {
        val full = Rect(0, 0, surfaceWidth, surfaceHeight)
        val inset = listOfNotNull(stableArea, visibleArea)
            .firstOrNull { !it.isEmpty && full.contains(it) && it.width() > surfaceWidth / 2 && it.height() > surfaceHeight / 2 }
            ?: full
        val edge = EDGE_DP * density
        return RectF(
            maxOf(inset.left.toFloat(), edge),
            maxOf(inset.top.toFloat(), edge),
            minOf(inset.right.toFloat(), surfaceWidth - edge),
            minOf(inset.bottom.toFloat(), surfaceHeight - edge),
        )
    }

    // --- Drawing ---

    private fun draw() {
        val target = surface ?: return
        if (!active || !MirrorSurfaceOwnership.isOwner(this) || !target.isValid) return
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return
        val density = (if (surfaceDpi > 0) surfaceDpi else BASELINE_DPI) / BASELINE_DPI.toFloat()
        val shown = gauges.frame(page, density)
        CarSurfaceCanvas.draw(carContext, target) { canvas ->
            gauges.renderer.draw(canvas, safeArea(density), shown)
        }
    }

    private companion object {
        const val TAG = "CarGaugesScreen"
        const val FRAME_MS = 200L
        const val BASELINE_DPI = 160
        const val EDGE_DP = 20f
    }
}
