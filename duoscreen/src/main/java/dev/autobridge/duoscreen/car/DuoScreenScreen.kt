package dev.autobridge.duoscreen.car

import androidx.annotation.DrawableRes
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.autobridge.duoscreen.R
import dev.autobridge.logging.StructuredLog
import dev.autobridge.duoscreen.DuoScreenController
import dev.autobridge.duoscreen.DuoScreenHost
import dev.autobridge.duoscreen.layout.DuoScreenPreset
import dev.autobridge.duoscreen.system.DuoScreenOps
import dev.autobridge.mirror.MirrorSurfaceOwnership

/**
 * The car side of a Duo Screen session: hands the host's Surface and gestures to
 * [dev.autobridge.duoscreen.DuoScreenController] and does nothing else itself.
 *
 * Panes start from the preset chosen in [DuoScreenStore] and are rearranged by hand in edit mode;
 * [DEFAULT_PANES] fills them only until an app has been picked on the phone.
 *
 * [embedded] is true when the screen is pushed inside the AutoBridge session (Multi-app in its
 * More list) rather than shown as the root of [DuoScreenSession]. AutoBridge is then the only
 * Android Auto entry the driver sees, and Exit returns to AutoBridge instead of closing the car app.
 * Either way the surface callback is taken through [MirrorSurfaceOwnership], the guard AutoBridge's
 * own surface screens use, so popping back cannot clear the callback of the screen underneath.
 */
class DuoScreenScreen(
    carContext: CarContext,
    private val embedded: Boolean = false
) : Screen(carContext), SurfaceCallback {
    private companion object {
        const val TAG = "AutoBridgeDuoScreen"

        /** Placeholder until the phone-side picker exists. */
        val DEFAULT_PANES = listOf<String?>("com.miui.calculator", "com.android.settings")
    }

    // The session belongs to the process, not to this Screen: see DuoScreenHost for why leaving
    // and coming back must not relaunch every pane.
    private val controller = DuoScreenHost.controller(carContext)

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                MirrorSurfaceOwnership.claim(this@DuoScreenScreen)
                carContext.getCarService(AppManager::class.java)
                    .setSurfaceCallback(this@DuoScreenScreen)
                // On root, the helper is started here; the panes that opened without it are
                // filled once it is up, and the setup card asking for it goes.
                DuoScreenOps.prepare(carContext) { DuoScreenHost.onBackendReady() }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                if (MirrorSurfaceOwnership.release(this@DuoScreenScreen)) {
                    carContext.getCarService(AppManager::class.java).setSurfaceCallback(null)
                }
                // The controller outlives this screen; it must not keep a dead one to call back.
                controller.chromeListener = null
                DuoScreenHost.onScreenGone()
            }
        })
    }

    init {
        // The drawn controls handle themselves; these two need a CarContext or a ScreenManager.
        controller.chromeListener = object : DuoScreenController.ChromeListener {
            override fun onPresetChanged(preset: DuoScreenPreset) {
                CarToast.makeText(carContext, preset.label(carContext), CarToast.LENGTH_SHORT).show()
            }

            override fun onChangeAppRequested(paneId: Int) {
                screenManager.push(DuoScreenAppPickerScreen(carContext, paneId))
            }

            override fun onMessage(text: String) {
                CarToast.makeText(carContext, text, CarToast.LENGTH_LONG).show()
            }

            override fun onKeyboardRequested(paneId: Int) {
                screenManager.push(DuoScreenKeyboardScreen(carContext, paneId) { text ->
                    controller.typeText(paneId, text)
                })
            }
        }
    }

    /**
     * Only Exit is left to the host. The layout, swap, reload and arrange controls are drawn by the
     * app on the bar between the panes ([dev.autobridge.duoscreen.chrome.DuoScreenChrome]): the host
     * draws its own buttons at a fixed, large size over the top of the panes, which is what covered
     * the map on a real head unit. [NavigationTemplate] refuses to build without an action strip,
     * and Exit is the one control worth keeping apart from the ones a driver taps by the dozen.
     */
    override fun onGetTemplate(): Template {
        // Leaving the screen only detaches (DuoScreenHost.KEEP_ALIVE_MS), by design, so
        // without this there is no way to get the panes off the car display short of waiting the
        // keep-alive out: every pane app keeps running on its own display behind whatever the driver
        // looked at next. This ends the session and then hands the car host back to its own
        // launcher, which is as far as an app can take "disconnect" — only the driver can end the
        // phone's Android Auto connection itself.
        val exit = Action.Builder()
            .setIcon(icon(R.drawable.ic_duo_exit))
            .setOnClickListener {
                val ended = DuoScreenHost.release()
                StructuredLog.i(TAG, "Exit requested; session ended=$ended embedded=$embedded")
                // Inside AutoBridge, Exit ends the panes and goes back to the AutoBridge screen it
                // came from; finishing the car app would close AutoBridge itself.
                if (embedded) screenManager.pop() else carContext.finishCarApp()
            }
            .build()

        // Without Shizuku or root the panes cannot run their apps. That is said on the car surface
        // itself, as a card over the panes (see SetupNotice), not in the host's message box: the
        // host cuts that to three lines and sets it apart from the panes it is about.
        return NavigationTemplate.Builder()
            .setActionStrip(ActionStrip.Builder().addAction(exit).build())
            // Without PAN here a host need not deliver drags and pinches at all; on a touch screen
            // it is not drawn.
            .setMapActionStrip(ActionStrip.Builder().addAction(Action.PAN).build())
            .build()
    }

    private fun icon(@DrawableRes resId: Int): CarIcon =
        CarIcon.Builder(IconCompat.createWithResource(carContext, resId)).build()

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        // A surface handed to a screen that no longer owns the callback belongs to its successor.
        if (!MirrorSurfaceOwnership.isOwner(this)) return
        val surface = surfaceContainer.surface ?: return
        val started = controller.start(
            surface,
            surfaceContainer.width,
            surfaceContainer.height,
            surfaceContainer.dpi,
            DEFAULT_PANES
        )
        if (!started) {
            StructuredLog.e(TAG, "Could not start the Duo Screen session on the car surface")
            return
        }
        // An app chosen in the picker (or on the phone) while the surface was away goes in now.
        controller.applyStoredSettings()
    }

    // Hands the Surface back without ending the session: the pane displays and the apps in them
    // stay, and the next onSurfaceAvailable resumes them rather than launching them again.
    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        if (MirrorSurfaceOwnership.isOwner(this)) controller.detach()
    }

    // A head unit can lay its own cards over part of the surface; the panes go in what is left.
    override fun onVisibleAreaChanged(visibleArea: android.graphics.Rect) = controller.setVisibleArea(visibleArea)

    // The part that stays clear whether or not the host's own button is showing.
    override fun onStableAreaChanged(stableArea: android.graphics.Rect) = controller.setStableArea(stableArea)

    override fun onClick(x: Float, y: Float) = controller.onClick(x.toInt(), y.toInt())

    override fun onScroll(distanceX: Float, distanceY: Float) =
        controller.onScroll(distanceX.toInt(), distanceY.toInt())

    override fun onFling(velocityX: Float, velocityY: Float) =
        controller.onFling(velocityX.toInt(), velocityY.toInt())

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) =
        controller.onScale(focusX.toInt(), focusY.toInt(), scaleFactor)
}
