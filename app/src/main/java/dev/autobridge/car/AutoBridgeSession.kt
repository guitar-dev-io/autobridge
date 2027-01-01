package dev.autobridge.car

import android.content.Intent
import android.util.Log
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
import androidx.car.app.Session
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.autobridge.browser.CarBrowserRuntime
import dev.autobridge.core.state.RuntimeContextStore
import dev.autobridge.remote.CarScreenController
import dev.autobridge.remote.RemoteRuntime

class AutoBridgeSession : Session(), CarScreenController.Host {
    private companion object {
        const val TAG = "AutoBridgeCarSession"
    }

    private var navigationLink: CarNavigationLink? = null

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                // Register this session so the Mobile Remote's command router can drive the car app
                // (navigation) through the SAME ScreenManager the car UI already uses.
                RemoteRuntime.ensureStarted(carContext)
                // A new connection may be a different head unit; its screens report their own
                // geometry as they attach, so nothing from the previous car is carried over.
                CarDisplayInfo.reset()
                // Start reading the car's adapter as soon as the car connects, if the person chose one.
                // A demo left running on the phone ends here, so a drive never starts on made-up data.
                dev.autobridge.obd.ObdConnection.stopDemo()
                runCatching { dev.autobridge.obd.ObdConnection.startIfWanted(carContext) }
                CarScreenController.register(this@AutoBridgeSession)
                // A live Session IS the Android Auto connection; nothing else observes the host
                // handshake. Without this the runtime context stayed false for the whole drive, so
                // the phone UI read "Not connected" and the Mobile Remote showed the car offline
                // while the head unit was plainly running our screens.
                CarConnectionMonitor.publish()
                // Odometer and fuel level for the fuel log, when the car reports them and the
                // driver has allowed it (CarFuelScreen asks); nothing happens otherwise.
                dev.autobridge.fuel.CarVehicleData.start(carContext)
                // What maintenance is due, as a phone notification: the drive is about to start.
                runCatching { dev.autobridge.maintenance.MaintenanceReminder.check(carContext) }
                // "Time for a break" every N hours of this connection, when the driver turned it on.
                runCatching { dev.autobridge.breakreminder.BreakReminder.start(carContext) }
                // A new stored fault code is announced on the car screen while the adapter is live.
                runCatching { CarDtcAlerts.start(carContext) }
                // A trip still in progress (the process may have been restarted) keeps its GPS count.
                runCatching { dev.autobridge.trip.TripGpsTracker.ensure(carContext) }
                runCatching { navigationLink = CarNavigationLink(carContext).also { it.start() } }
                dev.autobridge.logging.StructuredLog.i(TAG, "car session connected")
                ConnectionTimeline.record(ConnectionTimeline.Kind.SESSION_STARTED)
                CarSessionHistory.markStarted(carContext)
                dev.autobridge.display.PerformanceMode.acquire(carContext, "car_session")
                // The bridge learns about the connection here rather than polling for it, and
                // this is where a Send-to-Car that arrived while nothing was plugged in gets
                // replayed onto the head unit.
                dev.autobridge.bridge.AutoBridgeSessionManager.onCarConnected(carContext)
            }

            override fun onDestroy(owner: LifecycleOwner) {
                navigationLink?.stop()
                navigationLink = null
                dev.autobridge.breakreminder.BreakReminder.stop()
                CarDtcAlerts.stop(carContext)
                dev.autobridge.fuel.CarVehicleData.stop()
                CarScreenController.unregister(this@AutoBridgeSession)
                // A replacement session can be created before the outgoing one is destroyed, so the
                // registered host - not this callback - decides whether anything is still attached.
                // The host's own connection signal still counts after this session is gone: the car
                // stays connected while the driver is in Bridge Web, Duo Screen or Maps.
                CarConnectionMonitor.publish()
                val stillConnected = RuntimeContextStore.context.value.connected
                dev.autobridge.logging.StructuredLog.i(TAG, "car session destroyed connected=$stillConnected")
                ConnectionTimeline.record(ConnectionTimeline.Kind.SESSION_ENDED, "hostConnected=$stillConnected")
                dev.autobridge.display.PerformanceMode.release("car_session")
                dev.autobridge.bridge.AutoBridgeSessionManager.onCarDisconnected(carContext)
                // The browser renderer outlives individual screens on purpose, so the session is
                // the only correct place to tear its WebView down.
                CarBrowserRuntime.release()
                // The stack goes away with the session; its marker bookkeeping must go with it.
                CarNavigation.reset()
            }
        })
    }

    override fun onCreateScreen(intent: Intent): Screen {
        Log.i(TAG, "onCreateScreen action=${intent.action} data=${intent.data}")
        dev.autobridge.logging.StructuredLog.i(TAG, "onCreateScreen action=${intent.action}")
        // The combined home is content-bearing on connect (clock, now-playing, vehicle state) and
        // links to the grid launcher, media library and web surfaces, so the head unit is never a
        // blank screen. Back from any child returns here.
        // "Navigate to ..." from the assistant or another app opens over the home screen.
        navigateRequest(intent)?.let(::openNavigation)
        return try {
            CarHomeDashboardScreen(carContext)
        } catch (error: Throwable) {
            Log.e(TAG, "Unable to create CarHomeDashboardScreen", error)
            dev.autobridge.logging.StructuredLog.e(TAG, "CarHomeDashboardScreen failed: ${error.message}")
            throw error
        }
    }

    override fun onNewIntent(intent: Intent) {
        navigateRequest(intent)?.let(::openNavigation)
    }

    private fun navigateRequest(intent: Intent): String? =
        intent.takeIf { it.action == CarContext.ACTION_NAVIGATE }?.data?.toString()
            ?.let(dev.autobridge.browser.MapsHandoff::destinationFromLink)
            ?.takeUnless { CarMapsOnlyScreen.cameBack(carContext, it) }

    override fun showMap() {
        carContext.mainExecutor.execute { CarNavigation.open(screens, "CarMapScreen") { CarMapScreen(carContext) } }
    }

    override fun openNavigation(query: String) = carContext.mainExecutor.execute { listPlaces(query) }

    override fun offerMaps(destination: String) = carContext.mainExecutor.execute {
        CarNavigation.open(screens, "CarMapScreen") { CarMapScreen(carContext) }
        screens.push(CarMapsOnlyScreen(carContext, destination))
    }

    private fun listPlaces(query: String) {
        if (!dev.autobridge.navigation.route.RouteSettings.current().routingEnabled) {
            CarToast.makeText(carContext, carContext.getString(dev.autobridge.R.string.route_off_toast), CarToast.LENGTH_LONG).show()
            return
        }
        CarNavigation.open(screens, "CarMapScreen") { CarMapScreen(carContext) }
        screens.push(CarDestinationsScreen(carContext, query))
    }

    // --- CarScreenController.Host: navigation performed via the existing ScreenManager ---

    private val screens: ScreenManager get() = carContext.getCarService(ScreenManager::class.java)

    override fun pushBrowser(): CarScreenController.BrowserTarget {
        val browser = CarBrowserScreen(carContext)
        carContext.mainExecutor.execute {
            CarNavigation.open(screens, "CarBrowserScreen") { browser }
        }
        return browser
    }

    override fun pushMirror() {
        carContext.mainExecutor.execute {
            CarNavigation.open(screens, "MirrorCarScreen") { MirrorCarScreen(carContext) }
        }
    }

    override fun closeMirror() {
        carContext.mainExecutor.execute {
            // By type, not by marker: the agent opens the mirror without one. The controls come off
            // first so the mirror screen underneath is not started again on the way out.
            runCatching {
                val open = screens.screenStack
                (open.filterIsInstance<MirrorControlScreen>() + open.filterIsInstance<MirrorCarScreen>())
                    .forEach(screens::remove)
            }.onFailure { Log.w(TAG, "Mirror screen not closed", it) }
        }
    }

    override fun pushMedia() {
        carContext.mainExecutor.execute { screens.push(CarMediaCenterScreen(carContext)) }
    }

    override fun pushVideo(url: String, title: String) {
        carContext.mainExecutor.execute { CarVideoLauncher.open(screens, carContext, url, title) }
    }

    override fun pushBridgePlayer() {
        carContext.mainExecutor.execute {
            // Through CarNavigation like every other screen, so re-sending while the player is
            // already up returns to it instead of stacking a second copy whose surface callback
            // would fight the first one's.
            CarNavigation.open(screens, "CarBridgePlayerScreen") {
                dev.autobridge.bridge.CarBridgePlayerScreen(carContext)
            }
        }
    }

    override fun pushAgent() {
        carContext.mainExecutor.execute { screens.push(CarAgentScreen(carContext)) }
    }

    override fun popToHome() {
        carContext.mainExecutor.execute { screens.popToRoot() }
    }

    override fun pushSettings() {
        carContext.mainExecutor.execute { screens.push(CarSettingsScreen(carContext) {}) }
    }

    override fun showFeedback(message: String) {
        carContext.mainExecutor.execute {
            CarToast.makeText(carContext, message, CarToast.LENGTH_SHORT).show()
        }
    }
}
