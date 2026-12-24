package dev.autobridge.phonesplit

import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.Header
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.autobridge.R
import dev.autobridge.apps.QuickAppLauncher
import dev.autobridge.browser.CarBrowserRuntime
import dev.autobridge.browser.CarWebRenderer
import dev.autobridge.car.CarBrowserBookmarksScreen
import dev.autobridge.car.CarBrowserHistoryScreen
import dev.autobridge.car.CarIcons
import dev.autobridge.core.model.Feature
import dev.autobridge.core.policy.FeaturePolicy
import dev.autobridge.core.state.VehicleStateSession
import dev.autobridge.display.ScreenPowerController
import dev.autobridge.entertainment.ContentAddress
import dev.autobridge.logging.StructuredLog
import dev.autobridge.mirror.MirrorCoordinator
import dev.autobridge.mirror.MirrorSetupActivity
import dev.autobridge.mirror.MirrorSurfaceOwnership
import dev.autobridge.mirror.ProjectionService
import dev.autobridge.safety.BypassPolicyStore
import dev.autobridge.safety.ParkingStateStore

/**
 * Phone split (experimental): one phone app beside AutoBridge's browser, with no ADB, Shizuku or
 * root. The phone app's picture is the shared phone screen, so the phone has to stay on and shows
 * the same app; see [PhoneSplitSession].
 *
 * Parked only, and strictly: [PhoneSplitParkedGate] reads the real speed for this screen, because
 * the app-wide gate only reports and is fed a simulated PARKED. No speed counts as not parked.
 * The one exception is the user's own bypass ([BypassPolicyStore], off until they accept it), which
 * lifts the parked rule here as it does for the mirror and the rest of the app.
 */
class PhoneSplitCarScreen(carContext: CarContext) : Screen(carContext), SurfaceCallback, CarWebRenderer.Host {
    private companion object {
        const val TAG = "PHONE_SPLIT"

        /** Sharing starts on the phone and has no change signal, so it is asked for. */
        const val STATUS_POLL_MS = 1_000L
    }

    private val appManager = carContext.getCarService(AppManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val web = CarBrowserRuntime.renderer(carContext)
    private val session = PhoneSplitSession(carContext, web)
    private val vehicle = VehicleStateSession.acquire(carContext) {}

    /** The host's surface while it is lent to us, so parking again can draw without a new one. */
    private var surface: SurfaceContainer? = null
    private var active = false

    /** Whether the picked app has been opened since it was picked or sharing began. */
    private var opened = false

    private val status = object : Runnable {
        override fun run() {
            refreshStatus()
            if (active) handler.postDelayed(this, STATUS_POLL_MS)
        }
    }

    private val parked = PhoneSplitParkedGate(carContext, ::onParkedChanged)
    private val parkingListener: (ParkingStateStore.State) -> Unit = {
        carContext.mainExecutor.execute(::onParkedChanged)
    }

    private val bypassListener: (BypassPolicyStore.State) -> Unit = {
        carContext.mainExecutor.execute(::onParkedChanged)
    }

    private fun onParkedChanged() {
        if (!active) return
        if (allowed()) startPanes() else session.stop()
        invalidate()
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                active = true
                ParkingStateStore.addListener(parkingListener)
                BypassPolicyStore.addListener(bypassListener)
                MirrorSurfaceOwnership.claim(this@PhoneSplitCarScreen)
                appManager.setSurfaceCallback(this@PhoneSplitCarScreen)
                web.host = this@PhoneSplitCarScreen
                web.onExternalSignInRequired = { url -> carContext.mainExecutor.execute { openExternal(url) } }
                handler.post(status)
            }

            override fun onStop(owner: LifecycleOwner) {
                active = false
                handler.removeCallbacks(status)
                ParkingStateStore.removeListener(parkingListener)
                BypassPolicyStore.removeListener(bypassListener)
                session.release()
                surface = null
                if (web.host === this@PhoneSplitCarScreen) {
                    web.host = null
                    web.onExternalSignInRequired = null
                }
                if (MirrorSurfaceOwnership.release(this@PhoneSplitCarScreen)) appManager.setSurfaceCallback(null)
                ProjectionService.onCarSurfaceDisconnected(carContext)
            }

            // Read for as long as the screen exists, so coming back from the app list finds a
            // speed at once instead of the "parked?" page.
            override fun onCreate(owner: LifecycleOwner) = parked.start()

            override fun onDestroy(owner: LifecycleOwner) {
                parked.stop()
                vehicle.close()
            }
        })
    }

    private fun allowed(): Boolean =
        (BypassPolicyStore.overridesParked ||
            parked.state == ParkingStateStore.State.PARKED && ParkingStateStore.isParked) &&
            FeaturePolicy.app.isAvailable(Feature.MIRROR) && FeaturePolicy.app.isAvailable(Feature.BROWSER)

    // ------------------------------------------------------------------ template

    override fun onGetTemplate(): Template {
        if (!allowed()) return parkedOnlyTemplate()
        val top = ActionStrip.Builder()
            .addAction(button(R.drawable.ic_car_keyboard) { toggleKeyboard() })
            // Ends the screen sharing as well: nothing of this mode is left running after Exit.
            .addAction(button(R.drawable.ic_browser_exit_to_app) {
                session.stop()
                ProjectionService.stop(carContext)
                screenManager.pop()
            })
            .build()
        val side = ActionStrip.Builder()
            .addAction(button(R.drawable.ic_browser_split) { changeLayout(PhoneSplitStore.layout(carContext).next()) })
            .addAction(button(R.drawable.ic_menu_swap) { swap() })
            .addAction(button(CarIcons.APPS) { pickApp() })
            // Without PAN the host does not pass on scrolls and pinches.
            .addAction(Action.PAN)
            .build()
        return NavigationTemplate.Builder().setActionStrip(top).setMapActionStrip(side).build()
    }

    private fun parkedOnlyTemplate(): Template {
        val unknown = parked.state == ParkingStateStore.State.UNKNOWN
        val pane = Pane.Builder().addRow(
            Row.Builder().setTitle(string(R.string.phone_split_parked_title))
                .addText(string(if (unknown) R.string.phone_split_parked_unknown else R.string.phone_split_parked_moving))
                .build()
        )
        if (unknown) pane.addAction(
            Action.Builder().setTitle(string(R.string.phone_split_allow_speed)).setOnClickListener {
                parked.requestPermission { granted ->
                    toast(if (granted) R.string.car_speed_enabled else R.string.car_speed_denied)
                    invalidate()
                }
            }.build()
        )
        return PaneTemplate.Builder(pane.build())
            .setHeader(
                Header.Builder().setTitle(string(R.string.phone_split_title)).setStartHeaderAction(Action.BACK).build()
            )
            .build()
    }

    private fun button(@DrawableRes icon: Int, onClick: () -> Unit): Action =
        Action.Builder().setIcon(CarIcons.of(carContext, icon)).setOnClickListener(onClick).build()

    // ------------------------------------------------------------------ actions

    private fun changeLayout(next: PhoneSplitLayout) {
        PhoneSplitStore.setLayout(carContext, next)
        session.setLayout(next, PhoneSplitStore.isSwapped(carContext))
        toast(next.label)
    }

    private fun swap() {
        val swapped = !PhoneSplitStore.isSwapped(carContext)
        PhoneSplitStore.setSwapped(carContext, swapped)
        session.setLayout(PhoneSplitStore.layout(carContext), swapped)
    }

    /** The keyboard is the browser's; the phone app opens the phone's own, in its picture. */
    private fun toggleKeyboard() {
        if (PhoneSplitPane.WEB !in session.rects) return toast(R.string.phone_split_keyboard_web_only)
        session.focus(PhoneSplitPane.WEB)
        if (web.keyboardOpen) web.closeKeyboard() else web.openKeyboard()
    }

    private fun pickApp() = screenManager.pushForResult(PhoneSplitAppPickerScreen(carContext)) { picked ->
        val packageName = picked as? String ?: return@pushForResult
        PhoneSplitStore.setAppPackage(carContext, packageName)
        // An app chosen while only the web page is on screen would open unseen.
        if (PhoneSplitStore.layout(carContext) == PhoneSplitLayout.WEB_ONLY) {
            PhoneSplitStore.setLayout(carContext, PhoneSplitLayout.HALF)
        }
        // Opened by refreshStatus once the panes are back, which they are only while parked.
        opened = false
        if (!MirrorCoordinator.isProjectionReady) openSharingOnPhone()
    }

    private fun launchApp(packageName: String) {
        val launched = QuickAppLauncher.launch(carContext, packageName)
        StructuredLog.i(TAG, "open $packageName on the phone: $launched")
        if (!launched) toast(R.string.phone_split_app_failed)
    }

    /** Android only lets the user start screen sharing, on the phone itself. */
    private fun openSharingOnPhone() {
        runCatching {
            carContext.startActivity(MirrorSetupActivity.intent(carContext).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { StructuredLog.w(TAG, "could not open setup on the phone: ${it.message}") }
        toast(R.string.phone_split_continue_on_phone)
    }

    private fun refreshStatus() {
        val ready = MirrorCoordinator.isProjectionReady
        session.setMessage(if (ready) null else string(R.string.phone_split_start_sharing))
        if (!ready) opened = false
        else if (!opened && session.isRunning) {
            opened = true
            PhoneSplitStore.appPackage(carContext)?.let(::launchApp)
        }
    }

    // ------------------------------------------------------------------ surface

    private fun startPanes() {
        val container = surface ?: return
        val target = container.surface?.takeIf { it.isValid } ?: return
        if (session.isRunning) return
        if (!session.start(
                target, container.width, container.height, container.dpi,
                PhoneSplitStore.layout(carContext), PhoneSplitStore.isSwapped(carContext)
            )
        ) {
            toast(R.string.car_mirror_attach_failed)
            return
        }
        refreshStatus()
    }

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        if (!owns() || surfaceContainer.surface == null) return
        ProjectionService.onCarSurfaceConnected()
        session.stop()
        surface = surfaceContainer
        if (allowed()) startPanes()
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        if (!owns()) return
        session.stop()
        surface = null
        ProjectionService.onCarSurfaceDisconnected(carContext)
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        if (owns()) session.setVisibleArea(visibleArea)
    }

    private fun owns(): Boolean = active && MirrorSurfaceOwnership.isOwner(this)

    /** Every touch is checked against the parked state again, not only the drawing. */
    private fun touchable(): Boolean = owns() && allowed() && session.isRunning

    override fun onClick(x: Float, y: Float) {
        if (!touchable()) return
        ScreenPowerController.userActivity()
        if (!MirrorCoordinator.isProjectionReady && session.hit(x, y)?.pane == PhoneSplitPane.PHONE_APP) {
            return openSharingOnPhone()
        }
        if (!session.tap(x, y)) toast(R.string.phone_split_needs_accessibility)
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        if (!touchable()) return
        ScreenPowerController.userActivity()
        session.scroll(distanceX, distanceY)
    }

    override fun onFling(velocityX: Float, velocityY: Float) {
        if (touchable()) session.fling(velocityX, velocityY)
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        if (touchable()) session.scale(focusX, focusY, scaleFactor)
    }

    // ------------------------------------------------------------------ CarWebRenderer.Host

    override fun openBookmarks() = screenManager.pushForResult(CarBrowserBookmarksScreen(carContext)) { result ->
        (result as? String)?.let(web::load)
    }

    override fun openHistory() = screenManager.pushForResult(CarBrowserHistoryScreen(carContext)) { result ->
        (result as? String)?.let(web::load)
    }

    override fun openExternal(url: String) {
        startCarApp(Intent(Intent.ACTION_VIEW, Uri.parse(ContentAddress.https(url) ?: url)))
    }

    override fun startNavigation(destination: String) {
        startCarApp(Intent(CarContext.ACTION_NAVIGATE, Uri.parse("geo:0,0?q=" + Uri.encode(destination))))
    }

    private fun startCarApp(intent: Intent) {
        if (runCatching { carContext.startCarApp(intent) }.isFailure) toast(R.string.car_browser_no_external)
    }

    override fun showMessage(text: String) = CarToast.makeText(carContext, text, CarToast.LENGTH_SHORT).show()
    override fun openAppHome() = screenManager.popToRoot()
    override fun onBrowserStateChanged() = invalidate()

    // The rest of the browser's menu leads to screens of the full browser, which the Web card opens.
    override fun openFindInPage() = onlyInFullBrowser()
    override fun openAgent() = onlyInFullBrowser()
    override fun openDownloads() = onlyInFullBrowser()
    override fun openMediaCenter() = onlyInFullBrowser()
    override fun openNowPlaying() = onlyInFullBrowser()
    override fun openMediaLibrary() = onlyInFullBrowser()
    override fun openSettings() = onlyInFullBrowser()
    override fun openDiagnostics() = onlyInFullBrowser()
    override fun openMirror() = onlyInFullBrowser()
    override fun openSplitChooser() = onlyInFullBrowser()
    private fun onlyInFullBrowser() = toast(R.string.phone_split_full_browser_only)

    private fun string(@StringRes id: Int): String = carContext.getString(id)
    private fun toast(@StringRes id: Int) = CarToast.makeText(carContext, string(id), CarToast.LENGTH_LONG).show()
}
