package dev.autobridge.navigation.route

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import dev.autobridge.BuildConfig
import dev.autobridge.diagnostics.FeatureGuard
import dev.autobridge.i18n.AppLocale
import dev.autobridge.navigation.NavMap
import dev.autobridge.navigation.NavSettings
import dev.autobridge.navigation.Navigation
import dev.autobridge.navigation.offline.OfflineRegions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import dev.autobridge.navigation.offline.OfflineNames
import dev.autobridge.navigation.search.GooglePlaces
import dev.autobridge.navigation.search.PlaceSearch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The app side of native navigation: the one session, its server clients and its side effects. */
object NativeNavigation {
    private val scope = MainScope()
    private lateinit var app: Context
    internal lateinit var http: HttpClient
        private set
    private var geocoder: Pair<String, NominatimGeocoder>? = null
    private var voice: GuidanceVoice? = null
    private var spoken: String? = null
    private var serviceRunning = false
    private var simulation: Job? = null
    private var wasGuiding = false

    private val _autoDrive = MutableStateFlow(false)

    /** Android Auto's test mode: positions are made up along the route, and the screens say so. */
    val autoDrive: StateFlow<Boolean> = _autoDrive.asStateFlow()

    private val _interrupted = MutableStateFlow<InterruptedTrip?>(null)

    /** A trip that was still running when the app's process ended, offered again, never resumed by itself. */
    val interrupted: StateFlow<InterruptedTrip?> = _interrupted.asStateFlow()

    lateinit var session: NavigationSession
        private set

    fun install(context: Context) {
        app = context.applicationContext
        RouteSettings.restore(app)
        OfflineRegions.install(app)
        NavMap.open = { host -> MapPanelFeed(host) }
        // Identifies the app, as the OpenStreetMap services' usage policies require.
        http = UrlConnectionClient("AutoBridge/${BuildConfig.VERSION_NAME} (Android navigation)")
        val texts = NativeTexts(app)
        session = NavigationSession(
            scope,
            provider = {
                val config = RouteSettings.current()
                val server = ValhallaRoutingProvider(if (config.routingEnabled) config.endpoint else "", http)
                HybridRoutingProvider(config.routingMode, OfflineRegions.router, server)
            },
            texts = texts,
            options = {
                val c = RouteSettings.current()
                RouteOptions(c.avoidTolls, c.avoidHighways, c.autoReroute, c.profile,
                    // Only asked for where a screen would show them.
                    speedLimits = c.speedLimits && NavSettings.current().showSpeed)
            },
            clock = SystemClock::elapsedRealtime,
            matcher = { OfflineRegions.router }
        )
        _interrupted.value = TripMemory.read(app)
        scope.launch { session.guidance.collect { Navigation.setNative(it) } }
        scope.launch {
            session.state.collect { state ->
                followWithService(state.phase == SessionPhase.ACTIVE)
                remember(state)
                simulate(state.phase == SessionPhase.ACTIVE && _autoDrive.value)
                guide(state)
                speak(state)
            }
        }
        scope.launch {
            // "Arrived" is shown for a while, then the session ends and the widgets are handed back.
            session.state.map { it.phase }.distinctUntilChanged().collectLatest {
                if (it == SessionPhase.ARRIVED) {
                    delay(ARRIVED_FOR_MS)
                    session.stop()
                }
            }
        }
        scope.launch { LocationFeed.fix.filterNotNull().collect { if (simulation == null && !it.coarse) session.onLocation(it) } }
        scope.launch {
            LocationFeed.fix.filterNotNull().collect { fix ->
                if (!fix.estimated && LocationFeed.simulated == null && RouteSettings.current().arrivalEnergy) FeatureGuard.run(FeatureGuard.Feature.ENERGY) { TripEnergy.drove(app, fix) }
            }
        }
        scope.launch { RouteSettings.config.map { it.routingEnabled }.distinctUntilChanged().collect(::offerShare) }
        scope.launch {
            // Turning the routing flag off ends a trip and gives the widgets back.
            RouteSettings.config.collect { if (!it.routingEnabled && session.state.value.phase != SessionPhase.IDLE) session.stop() }
        }
    }

    /** "Navigate with AutoBridge" is in the share sheet only while routing is switched on. */
    private fun offerShare(on: Boolean) {
        runCatching {
            app.packageManager.setComponentEnabledSetting(
                ComponentName(app.packageName, "dev.autobridge.navigation.route.NavigateShare"),
                if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
        }.onFailure { Log.w("AutoBridgeRoute", "cannot change the share target", it) }
    }

    fun setAutoDrive(on: Boolean) {
        _autoDrive.value = on
        simulate(on && session.state.value.phase == SessionPhase.ACTIVE)
    }

    private fun simulate(wanted: Boolean) {
        if (!wanted) {
            simulation?.cancel()
            simulation = null
            LocationFeed.simulate(null)
            return
        }
        if (simulation != null) return
        simulation = scope.launch {
            var followed: Route? = null
            var drive: RouteSimulator? = null
            while (true) {
                val route = session.state.value.route ?: break
                if (route !== followed) {
                    followed = route
                    drive = RouteSimulator(route, testSpeed())
                }
                drive?.next(SystemClock.elapsedRealtime())?.let {
                    LocationFeed.simulate(it)
                    session.onLocation(it)
                }
                delay(1_000L)
            }
        }
    }

    /** For trying the map at speed: `adb shell setprop debug.autobridge.drive_kmh 120`, debug builds only. */
    private suspend fun testSpeed(): Double? = if (!BuildConfig.DEBUG) null else withContext(Dispatchers.IO) {
        runCatching {
            ProcessBuilder("getprop", "debug.autobridge.drive_kmh").start().inputStream.bufferedReader().use { it.readText() }
                .trim().toDoubleOrNull()?.takeIf { it in 10.0..200.0 }?.div(3.6)
        }.getOrNull()
    }

    /** Keeps the destination of a running trip, so it can be offered again after a restart. */
    private fun remember(state: SessionState) {
        if (state.phase == SessionPhase.ACTIVE) {
            val destination = state.destination ?: return
            wasGuiding = true
            _interrupted.value = null
            if (!_autoDrive.value) TripMemory.save(app, destination, state.remainingWaypoints)
        } else if (wasGuiding) {
            // Arrived or stopped on purpose: nothing to offer again.
            wasGuiding = false
            TripMemory.clear(app)
        }
    }

    /** Plans the interrupted trip again, from here. */
    suspend fun resume(): Boolean {
        val trip = _interrupted.value ?: return false
        val planned = plan(trip.destination, trip.waypoints)
        if (planned) _interrupted.value = null
        return planned
    }

    /** Keeps a trip that another app now guides, to be offered here if that app stops on the way. */
    fun keep(destination: Destination, stops: List<Destination>) {
        TripMemory.save(app, destination, stops)
        _interrupted.value = InterruptedTrip(destination, stops)
    }

    fun forgetInterrupted() {
        _interrupted.value = null
        TripMemory.clear(app)
    }

    val suggester by lazy { PlaceSuggester(http) }

    /** Unknown counts as online: a request then finds out. */
    val online: Boolean get() = !dev.autobridge.BuildConfig.OFFLINE_ROUTING || OfflineRegions.online

    /** Search by name and by kind, over the servers and the downloaded maps together. */
    val places by lazy {
        PlaceSearch(::search, suggester, OfflineNames, { online },
            google = { google.takeIf { RouteSettings.current().asksGoogleForList } })
    }

    private val google by lazy { GooglePlaces(http, ::language) }

    private fun language(): String = AppLocale.rebase(app).resources.configuration.locales[0].language

    fun search(): NominatimGeocoder {
        val endpoint = RouteSettings.current().geocoder
        geocoder?.takeIf { it.first == endpoint }?.let { return it.second }
        return NominatimGeocoder(endpoint, http, language()).also { geocoder = endpoint to it }
    }

    /**
     * A current position, waiting briefly for GPS and settling for a close enough network one;
     * null without permission or either.
     */
    suspend fun currentPosition(): GeoPoint? {
        LocationFeed.fix.value?.takeIf { !it.coarse }?.let { return it.point }
        LocationFeed.acquire(app)
        return try {
            val rough = LocationFeed.fix.value?.let(FixChooser::canStartFrom) == true
            val gps = withTimeoutOrNull(if (rough) GPS_PREFERRED_MS else FIX_WAIT_MS) {
                LocationFeed.fix.filterNotNull().first { !it.coarse }
            }
            (gps ?: LocationFeed.fix.value?.takeIf(FixChooser::canStartFrom))?.point
        } finally {
            LocationFeed.release(app)
        }
    }

    /** Plans from where the phone is now. False when there is no position to start from. */
    suspend fun plan(destination: Destination, stops: List<Destination> = emptyList()): Boolean {
        val origin = currentPosition() ?: return false
        session.plan(origin, destination, stops)
        return true
    }

    fun start() {
        val state = session.state.value
        state.destination?.let { SavedPlaces.used(app, it) }
        session.start()
    }

    fun stop() = session.stop()

    private fun followWithService(wanted: Boolean) {
        if (wanted == serviceRunning) return
        val intent = Intent(app, NativeNavigationService::class.java)
        if (wanted) {
            if (!LocationFeed.permitted(app)) return
            // Refused when started from the background; guidance then lasts while a screen is up.
            serviceRunning = runCatching { app.startForegroundService(intent) }
                .onFailure { Log.w("AutoBridgeRoute", "navigation service not started", it) }.isSuccess
        } else {
            app.stopService(intent)
            serviceRunning = false
        }
    }

    /** Speaks each instruction once when it comes near, and again just before it. */
    private fun speak(state: SessionState) {
        if (state.phase == SessionPhase.IDLE || state.phase == SessionPhase.ACTIVE && !RouteSettings.current().voice) {
            voice?.close()
            voice = null
            spoken = null
            return
        }
        if (state.phase != SessionPhase.ACTIVE) return
        val progress = state.progress ?: return
        val next = progress.next ?: return
        if (progress.offRoute || state.gpsLost) return
        val stage = SpeechPlan.stage(progress.distanceToNextM, progress.speedMps.toDouble(), progress.fast) ?: return
        val key = "${next.beginIndex}:$stage:${state.route?.points?.size}"
        if (key == spoken) return
        spoken = key
        FeatureGuard.run(FeatureGuard.Feature.VOICE) {
            val speaker = voice ?: GuidanceVoice(app).also { voice = it }
            speaker.announce(key, next, progress.distanceToNextM.takeIf { stage != SpeechPlan.Stage.NOW })
        }
    }

    /** Tells the position feed which road to go on along where GPS falls silent. */
    private fun guide(state: SessionState) {
        val progress = state.progress
        when {
            state.phase != SessionPhase.ACTIVE || progress == null || progress.offRoute || _autoDrive.value -> LocationFeed.follow(null)
            !progress.estimated -> LocationFeed.follow(state.route, progress.traveledM, progress.timeMs)
        }
    }

    /**
     * Sends a place chosen on the phone to the car. Phone and car share this one session, so with
     * a car connected its map offers the route at once; otherwise the place waits for the car, as
     * an unfinished trip does. Returns false when there is no position to plan from.
     */
    suspend fun sendToCar(destination: Destination, stops: List<Destination> = emptyList(), connected: Boolean): Boolean {
        if (connected) return plan(destination, stops)
        TripMemory.save(app, destination, stops, sent = true)
        _interrupted.value = InterruptedTrip(destination, stops, sent = true)
        return true
    }

    private const val ARRIVED_FOR_MS = 30_000L
    private const val FIX_WAIT_MS = 10_000L
    private const val GPS_PREFERRED_MS = 3_000L
}
