package dev.autobridge.car

import dev.autobridge.navigation.NavPosition
import dev.autobridge.navigation.NavRect
import dev.autobridge.navigation.NavSettings
import dev.autobridge.navigation.NavSize
import dev.autobridge.navigation.NavSlot
import dev.autobridge.navigation.NavSplit
import dev.autobridge.navigation.NavVariant
import dev.autobridge.navigation.NavWidgetRenderer
import dev.autobridge.navigation.Navigation
import dev.autobridge.navigation.NavigationAccess
import dev.autobridge.navigation.NavigationWidget
import kotlinx.coroutines.flow.combine
import android.graphics.Paint
import android.graphics.Rect
import dev.autobridge.navigation.route.FloatingMap
import dev.autobridge.navigation.route.MapPanelFeed
import dev.autobridge.navigation.route.NativeNavigation
import dev.autobridge.navigation.route.RouteSettings
import dev.autobridge.navigation.route.SessionPhase
import dev.autobridge.safety.SafetyEnforcement
import dev.autobridge.safety.ParkingStateStore
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.autobridge.R
import dev.autobridge.bridge.AutoBridgeSessionManager
import dev.autobridge.bridge.BridgePlaybackState
import dev.autobridge.bridge.BridgeSource
import dev.autobridge.bridge.BridgeStore
import dev.autobridge.audio.WebMediaStatus
import dev.autobridge.media.WebMediaHub
import dev.autobridge.bridge.EngineKind
import dev.autobridge.core.state.VehicleStateSession
import dev.autobridge.logging.StructuredLog
import dev.autobridge.settings.AppearanceStore
import dev.autobridge.library.HomeSection
import dev.autobridge.livemap.LiveMapCarActions
import dev.autobridge.livemap.LiveMapFeature
import dev.autobridge.livemap.LiveMapSession
import dev.autobridge.radio.RadioQueue
import dev.autobridge.radio.RadioRepository
import dev.autobridge.mirror.MirrorSurfaceOwnership
import dev.autobridge.mirror.ProjectionService
import dev.autobridge.obd.PhoneCompass
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import dev.autobridge.display.SystemStats
import dev.autobridge.design.AppearanceSpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * AutoBridge Home Dashboard.
 *
 * The home is drawn by the app on the car surface (NavigationTemplate) under a compact AutoBridge
 * header: the Now Playing card with its previous / play-pause / next buttons (or, with no session
 * yet, an empty-state card in the same place) beside the 3 × 2 grid
 * of [HomeMenuCard]s (TV, Radio, Web browser, YouTube, YouTube Music, Streaming), then the items
 * recently sent from the phone with the queue button - so it reads as one dark design system
 * instead of host-styled tiles. Layout is computed from the surface size,
 * density and the host's stable area ([HomeDashboardLayout]); Android Auto's own rail, bottom bar,
 * clock and status icons sit outside the surface and are never drawn over or imitated.
 *
 * Every section shows real state: [HomeDashboardContent] reads the bridge's own session snapshot,
 * the recents the phone sent, and the play queue. A section with nothing in it shows its empty
 * state in place rather than collapsing, so the cards never move.
 *
 * Everything else, and a rotary-friendly route to the six cards, is behind the single action-strip
 * button ([CarHomeMoreScreen]). Hosts older than Car API 5 cannot deliver surface taps, so they keep
 * the previous host-drawn grid.
 *
 * This screen only navigates; each feature owns its own state, so returning here never destroys a
 * browser page, media playback, or mirror session.
 */
class CarHomeDashboardScreen(
    carContext: CarContext,
    private val page: Int = 0
) : Screen(carContext), SurfaceCallback {
    private val speedSubscription = dev.autobridge.speed.SpeedManager.acquire(carContext)
    private val vehicleStateSession = VehicleStateSession.acquire(carContext) {
        ProjectionService.stop(carContext)
        carContext.finishCarApp()
    }

    // --- Surface-drawn menu state ---
    private val appManager = carContext.getCarService(AppManager::class.java)
    private val extensionEntries by lazy { CarExtensions.moreEntries(carContext, screenManager) }
    /** The six cards the user chose plus any the flavor adds (Multi-app, Desktop browser). */
    private var menuItems: List<HomeMenuItem> = emptyList()
    private val dashboardRenderer by lazy { HomeDashboardRenderer(carContext) }
    private val handler = Handler(Looper.getMainLooper())
    private var surface: Surface? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var surfaceDpi = 0
    private var stableArea: Rect? = null
    private var visibleArea: Rect? = null
    private var dashboardLayout: HomeDashboardLayout? = null
    /** The sections to draw, re-read whenever this screen comes back to the front. */
    private var content = HomeDashboardContent()
    private var scroll = 0f
    /** The navigation widget's share of the screen while a trip runs; see [navSplit]. */
    private val navRenderer by lazy { NavWidgetRenderer(carContext) }
    private val floatingMap by lazy { FloatingMap(carContext, "car") { renderMenu() } }
    private var floatingFeed: MapPanelFeed? = null
    private var widgetFeed: MapPanelFeed? = null
    /** The map home's large map; asked for nothing while that home is off. */
    private var homeFeed: MapPanelFeed? = null
    private val mapPane by lazy { MapHomePane(carContext) }
    private var widgetWatch: Job? = null
    private var homeWatch: Job? = null
    private var overviewEnd: Job? = null
    private var laidOutTitle: String? = null
    /** Where the navigation widget was last drawn; a tap there opens the full map. */
    private var widgetArea: NavRect? = null
    private var navArea: NavRect? = null
    private var navWatch: Job? = null
    private var floatingWatch: Job? = null
    private var pressed: HomeHit? = null
    private var active = false

    /** The experimental Google Maps pane; null while the feature is off, and then nothing differs. */
    private var liveMap: LiveMapHomeWidget? = null
    private var liveMapWatch: Job? = null
    private var liveMapRetry: Runnable? = null

    /**
     * What the car browser's page is playing, read once a second while the home is on screen.
     *
     * Playback started from Quick Access (YouTube, a radio site, any page) runs in the car browser,
     * not through the bridge, so [AutoBridgeSessionManager] never hears of it. The browser hands its
     * page audio to [WebMediaHub] for the media session already; reading the same source here is
     * what lets the Now Playing card show it and its buttons drive it.
     */
    private var web: WebNow? = null

    private data class WebNow(val source: dev.autobridge.media.WebMediaSource, val url: String, val status: WebMediaStatus)

    /**
     * Repaints the Now Playing card from the status the media service republishes each second,
     * so the WebView is probed once (by the service) rather than twice.
     */
    private val webStatusListener: () -> Unit = {
        if (active) readWeb()
    }

    /**
     * The shared media session: TV, radio, playlists and local audio play here without going
     * through the bridge, so without it the card showed nothing (or an old bridge item) while the
     * radio was on. See [NowPlayingChoice] for which source wins.
     */
    private val mediaPlayback = dev.autobridge.media.MediaPlaybackClient(carContext)
    private var sessionPlayer: androidx.media3.common.Player? = null
    private val sessionListener = object : androidx.media3.common.Player.Listener {
        override fun onEvents(player: androidx.media3.common.Player, events: androidx.media3.common.Player.Events) {
            if (active) onSessionChanged()
        }
    }

    /** Moves the card's progress bar while the session plays; events do not fire for position. */
    private val sessionTick = object : Runnable {
        override fun run() {
            if (!active) return
            if (nowPlayingSource() == NowPlayingChoice.Source.SESSION) renderMenu()
            handler.postDelayed(this, SESSION_TICK_MS)
        }
    }

    /** Whether the car's readings have a place on the home; see [HomeVehicleLine.isWanted]. */
    private var showVehicle = false
    private var vehicleWatch: Job? = null

    private fun refreshVehicle() {
        val wanted = HomeVehicleLine.isWanted(carContext)
        if (wanted != showVehicle) dashboardLayout = null
        showVehicle = wanted
    }

    /** Follows the phone's compass while the home is on screen. */
    private var compassWatch: Job? = null
    private var drawnHeading: Float? = null

    /** True when the tape has moved enough to be worth a repaint of the dashboard. */
    private fun headingMoved(): Boolean {
        val now = PhoneCompass.degrees() ?: return false
        val drawn = drawnHeading ?: return true
        return abs((now - drawn + 540f) % 360f - 180f) >= COMPASS_MIN_TURN
    }

    /** Repaints the Now Playing card as the live session plays, pauses and moves on. */
    private val scope = MainScope()
    private var sessionWatch: Job? = null
    private var appearanceWatch: Job? = null
    /** Follows a card changed on the phone while the home is on screen. */
    private var cardsWatch: Job? = null
    /** Redraws the header's CPU / RAM / temperature line while the home is on screen. */
    private var statusWatch: Job? = null

    /**
     * Thumbnails for the hero and the rows.
     *
     * A cached still is handed straight to the renderer; one that has to be fetched arrives later
     * and repaints the dashboard once, which is why this is a callback and not a blocking read.
     * Everything without a still keeps its fallback artwork for good.
     */
    private val thumbnails = HomeDashboardRenderer.Thumbnails { url ->
        CarThumbnails.bitmap(carContext, url) { renderMenu() }
    }

    /** onClick reaches a SurfaceCallback from Car API 5; older hosts keep the host-drawn grid. */
    private val drawsMenu: Boolean by lazy { page == 0 && carContext.carAppApiLevel >= 5 }

    init {
        dev.autobridge.apps.QuickLaunchStore.seedDefaultsIfNeeded(carContext)
        maybeResumeLastSession()
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                if (!drawsMenu) return
                active = true
                pressed = null
                refreshContent()
                MirrorSurfaceOwnership.claim(this@CarHomeDashboardScreen)
                appManager.setSurfaceCallback(this@CarHomeDashboardScreen)
                sessionWatch = scope.launch { AutoBridgeSessionManager.state.collect { renderMenu() } }
                // Settings > Appearance can change while the car runs; renderMenu lays out again
                // when the look it reads differs from the one the layout was built for.
                appearanceWatch = scope.launch { AppearanceStore.spec.collect { renderMenu() } }
                cardsWatch = scope.launch {
                    HomeCards.changes.drop(1).collect {
                        refreshContent()
                        renderMenu()
                    }
                }
                NavigationAccess.refresh(carContext)
                navWatch = scope.launch {
                    combine(Navigation.state, NavSettings.config) { _, _ -> }.collect { renderMenu() }
                }
                val widget = MapPanelFeed(carContext) { it.mapEnabled && it.dashboardMap }
                widgetFeed = widget
                widgetWatch = scope.launch { widget.changes.collect { renderMenu() } }
                val large = MapPanelFeed(carContext, ::density) { it.mapEnabled && it.mapHome }
                homeFeed = large
                homeWatch = scope.launch {
                    launch { large.changes.collect { renderMenu() } }
                    // The number on the map moves with the car, not with the next picture.
                    dev.autobridge.speed.SpeedManager.speed
                        .map { NavigationWidget.speedKmh()?.toInt() }.distinctUntilChanged()
                        .collect { if (RouteSettings.current().mapHome) renderMenu() }
                }
                val feed = MapPanelFeed(carContext) { it.mapEnabled && it.floatingMap }
                floatingFeed = feed
                floatingWatch = scope.launch {
                    combine(feed.changes, RouteSettings.config, NativeNavigation.session.state) { _, _, _ -> }.collect { renderMenu() }
                }
                liveMapWatch = scope.launch {
                    launch { LiveMapFeature.changes.drop(1).collect { restartSurface() } }
                    LiveMapSession.status.collect { if (liveMap != null) renderMenu() }
                }
                statusWatch = scope.launch {
                    while (isActive) {
                        delay(STATUS_REFRESH_MS)
                        if (AppearanceStore.current().let { if (it.carSameLook) it else AppearanceSpec.DEFAULT }.carSystemStatus) renderMenu()
                    }
                }
                vehicleWatch = scope.launch {
                    while (isActive) {
                        delay(VEHICLE_REFRESH_MS)
                        val had = showVehicle
                        refreshVehicle()
                        if (showVehicle || had) renderMenu()
                    }
                }
                PhoneCompass.start(carContext, this@CarHomeDashboardScreen)
                compassWatch = scope.launch {
                    while (isActive) {
                        delay(COMPASS_REFRESH_MS)
                        if (headingMoved()) renderMenu()
                    }
                }
                WebMediaHub.addStatusListener(webStatusListener)
                readWeb()
                watchSession()
                // The surface may have survived the screen above (both are surface templates).
                renderMenu()
            }

            override fun onStop(owner: LifecycleOwner) {
                if (!drawsMenu) return
                active = false
                sessionWatch?.cancel()
                sessionWatch = null
                appearanceWatch?.cancel()
                appearanceWatch = null
                cardsWatch?.cancel()
                cardsWatch = null
                navWatch?.cancel()
                navWatch = null
                floatingWatch?.cancel()
                floatingWatch = null
                floatingFeed?.close()
                floatingFeed = null
                widgetWatch?.cancel()
                widgetWatch = null
                widgetFeed?.close()
                widgetFeed = null
                overviewEnd?.cancel()
                overviewEnd = null
                homeWatch?.cancel()
                homeWatch = null
                homeFeed?.close()
                homeFeed = null
                liveMapWatch?.cancel()
                liveMapWatch = null
                statusWatch?.cancel()
                statusWatch = null
                vehicleWatch?.cancel()
                vehicleWatch = null
                compassWatch?.cancel()
                compassWatch = null
                PhoneCompass.stop(this@CarHomeDashboardScreen)
                WebMediaHub.removeStatusListener(webStatusListener)
                unwatchSession()
                handler.removeCallbacksAndMessages(null)
                releaseSurface()
                if (MirrorSurfaceOwnership.release(this@CarHomeDashboardScreen)) appManager.setSurfaceCallback(null)
            }

            override fun onDestroy(owner: LifecycleOwner) {
                mediaPlayback.disconnect()
                vehicleStateSession.close()
                speedSubscription.close()
                scope.cancel()
            }
        })
    }

    override fun onGetTemplate(): Template = if (drawsMenu) menuTemplate() else gridTemplate()

    // --- Surface-drawn home menu ---

    private fun menuTemplate(): Template =
        // NavigationTemplate requires a non-empty action strip; its one icon-only action is the
        // way to every secondary destination. Never Action.APP_ICON here (see CarBrowserScreen).
        NavigationTemplate.Builder()
            .setActionStrip(
                ActionStrip.Builder()
                    .addAction(
                        Action.Builder()
                            .setIcon(CarIcons.of(carContext, CarIcons.APPS))
                            .setOnClickListener { openMore() }
                            .build()
                    )
                    // The gauges are glanced at while driving, so they sit beside the menu button
                    // instead of two taps deep in it (they are still listed under More).
                    .addAction(
                        Action.Builder()
                            .setIcon(CarIcons.of(carContext, R.drawable.ic_tile_gauge))
                            .setOnClickListener { openGauges() }
                            .build()
                    )
                    .build()
            )
            .build()

    private fun openGauges() {
        // A surface screen takes the surface over, so this one lets go of it first, like the
        // browser and video actions do.
        releaseSurface()
        CarNavigation.open(screenManager, "CarGaugesScreen") { CarGaugesScreen(carContext) }
    }

    private fun openMore() {
        screenManager.push(CarHomeMoreScreen(carContext, ::requestSafety))
    }

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        val next = surfaceContainer.surface ?: return
        if (next !== surface) releaseSurface()
        surface = next
        surfaceWidth = surfaceContainer.width
        surfaceHeight = surfaceContainer.height
        surfaceDpi = surfaceContainer.dpi
        dashboardLayout = null
        StructuredLog.i(TAG, "surface ${surfaceWidth}x$surfaceHeight dpi=$surfaceDpi")
        CarDisplayInfo.record(surfaceWidth, surfaceHeight, surfaceDpi, source = "home")
        attachLiveMap(next)
        renderMenu()
    }

    /**
     * Hands the surface to the live map's compositor when the feature is on; see [LiveMapHomeWidget].
     *
     * Coming back from a screen that drew through a virtual display, the system lets go of the
     * surface a moment after that display was released, and until then nobody else can connect to
     * it. So a refusal is tried again shortly, and nothing is painted meanwhile: a frame of the
     * plain home would take the connection for itself.
     */
    private fun attachLiveMap(target: Surface, triesLeft: Int = LIVE_MAP_RETRIES) {
        if (liveMap != null || !LiveMapFeature.isEnabled(carContext) || surfaceWidth <= 0 || surfaceHeight <= 0) return
        dev.autobridge.display.CarSurfaceCanvas.cancelDeferred()
        val widget = LiveMapHomeWidget(carContext)
        if (widget.attach(target, surfaceWidth, surfaceHeight, surfaceDpi, safeArea(), density())) {
            liveMap = widget
            return
        }
        if (triesLeft <= 0) return
        val again = Runnable {
            liveMapRetry = null
            if (surface !== target || !active || !MirrorSurfaceOwnership.isOwner(this)) return@Runnable
            attachLiveMap(target, triesLeft - 1)
            dashboardLayout = null
            renderMenu()
        }
        liveMapRetry = again
        handler.postDelayed(again, LIVE_MAP_RETRY_MS)
    }

    /**
     * The feature was switched while the home is up. The surface has to change hands between two
     * kinds of drawing, so it is given back and asked for again, as when another screen returns it.
     */
    private fun restartSurface() {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        releaseSurface()
        dashboardLayout = null
        appManager.setSurfaceCallback(this)
    }

    /** A tap on the live map: its controls, or a word on why the picture itself does nothing. */
    private fun onLiveMapTap(tap: LiveMapHomeWidget.Tap) {
        val action = tap.action
        val message = when {
            action == null -> R.string.live_map_toast_read_only.takeIf { LiveMapSession.status.value.isLive }
            liveMap?.resize(action) == true -> {
                dashboardLayout = null
                null
            }
            else -> LiveMapCarActions.run(carContext, action)
        }
        message?.let { CarToast.makeText(carContext, carContext.getString(it), CarToast.LENGTH_LONG).show() }
        renderMenu()
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        if (!MirrorSurfaceOwnership.isOwner(this)) return
        releaseSurface()
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        StructuredLog.i(TAG, "stable area $stableArea")
        CarDisplayInfo.recordStableArea(stableArea.left, stableArea.top, stableArea.right, stableArea.bottom, source = "home")
        this.stableArea = Rect(stableArea)
        dashboardLayout = null
        renderMenu()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        StructuredLog.i(TAG, "visible area $visibleArea")
        CarDisplayInfo.recordVisibleArea(visibleArea.left, visibleArea.top, visibleArea.right, visibleArea.bottom, source = "home")
        this.visibleArea = Rect(visibleArea)
        dashboardLayout = null
        renderMenu()
    }

    override fun onClick(x: Float, y: Float) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this) || pressed != null) return
        // The live map is a pane over everything the home paints, so it is asked first.
        liveMap?.tap(x, y)?.let { return onLiveMapTap(it) }
        // The floating map is on top, so it is asked first.
        val floating = floatingMap.hit(x, y)
        if (floating != FloatingMap.Hit.NONE) {
            if (floating == FloatingMap.Hit.OPEN) {
                releaseSurface()
                CarNavigation.open(screenManager, "CarMapScreen") { CarMapScreen(carContext) }
            } else {
                // Moving and resizing wait for a parked car; closing and folding do not.
                val adjusts = floating == FloatingMap.Hit.MOVE || floating == FloatingMap.Hit.SIZE
                if (adjusts && !SafetyEnforcement.gateParked(ParkingStateStore.isParked)) {
                    CarToast.makeText(carContext, carContext.getString(R.string.route_parked_only), CarToast.LENGTH_SHORT).show()
                } else floatingMap.apply(floating)
            }
            return
        }
        mapPane.hit(x, y)?.let { return onMapButton(it) }
        val tapped = widgetArea
        if (tapped != null && RouteSettings.current().mapEnabled &&
            x >= tapped.left && x < tapped.right && y >= tapped.top && y < tapped.bottom
        ) {
            releaseSurface()
            CarNavigation.open(screenManager, "CarMapScreen") { CarMapScreen(carContext) }
            return
        }
        val layout = dashboardLayout ?: return
        val hit = layout.hit(x, y, scroll) ?: return
        when (hit.region) {
            HomeRegion.SCROLL_UP -> return scrollMenuBy(-layout.scrollStep)
            HomeRegion.SCROLL_DOWN -> return scrollMenuBy(layout.scrollStep)
            else -> Unit
        }
        val action = actionFor(hit) ?: return

        // Short pressed flash on whatever was touched, then the action it stands for.
        pressed = hit
        renderMenu()
        handler.postDelayed({
            pressed = null
            if (!active) return@postDelayed
            action()
            // An action that opened something has already handed the surface over and this draws
            // nothing; one that could not (an address no engine accepts) leaves the home intact,
            // and this is what takes the pressed flash back off it.
            renderMenu()
        }, HomeDashboardTheme.PRESS_FEEDBACK_MS)
    }

    /** The map home's own buttons. The whole route goes back to the vehicle by itself after a while. */
    private fun onMapButton(hit: MapHomePane.Hit) {
        val feed = homeFeed ?: return
        overviewEnd?.cancel()
        overviewEnd = null
        when (hit) {
            MapHomePane.Hit.TILT -> RouteSettings.update(carContext) { it.copy(perspective = !it.perspective) }
            MapHomePane.Hit.FOLLOW -> feed.overview.value = false
            MapHomePane.Hit.OVERVIEW -> {
                feed.overview.value = true
                overviewEnd = scope.launch {
                    delay(OVERVIEW_FOR_MS)
                    feed.overview.value = false
                }
            }
        }
        renderMenu()
    }

    /**
     * What a tap does, or null when there is nothing behind it.
     *
     * Each action is responsible for releasing the surface *if* it hands it to another producer:
     * the browser, video and player screens attach their own (VirtualDisplay / decoder) and cannot
     * while this screen is still connected. Releasing unconditionally would blank the home on the
     * one path that stays here, which is a send the router refuses.
     */
    private fun actionFor(hit: HomeHit): (() -> Unit)? {
        webPlaying()?.let { now -> webAction(hit, now)?.let { return it } }
        if (nowPlayingSource() == NowPlayingChoice.Source.SESSION) sessionAction(hit)?.let { return it }
        return bridgeAction(hit)
    }

    /** The card's buttons on the media session: the same actions as the wheel and the media card. */
    private fun sessionAction(hit: HomeHit): (() -> Unit)? = when (hit.region) {
        HomeRegion.CONTINUE -> {
            {
                val uri = sessionUri()
                val title = mediaPlayback.currentTitle.orEmpty()
                releaseSurface()
                // A video item opens the video screen, which adopts the channel already loaded
                // instead of restarting it; audio opens the session's own Now Playing screen.
                if (mediaPlayback.hasVideo && uri != null) {
                    CarVideoLauncher.open(screenManager, carContext, uri, title)
                } else if (sessionIsLiveAudio()) {
                    // Radio (a live stream with no length): the car's radio Now Playing, the same
                    // screen a station tap in the radio grid opens.
                    CarNavigation.open(screenManager, "CarRadioNowPlayingScreen") { CarRadioNowPlayingScreen(carContext) }
                } else {
                    CarNavigation.open(screenManager, "CarNowPlayingScreen") { CarNowPlayingScreen(carContext) }
                }
            }
        }
        HomeRegion.CONTROL_PLAY -> {
            {
                // isPlayRequested, not isPlaying: a stream still buffering is "on", and pausing it
                // is what the tap means; isPlaying read false there and the tap started it again.
                if (mediaPlayback.isPlayRequested) mediaPlayback.pause() else mediaPlayback.resume()
                renderMenu()
            }
        }
        HomeRegion.CONTROL_PREVIOUS -> if (!mediaPlayback.hasPrevious) null else {
            { mediaPlayback.previous() }
        }
        HomeRegion.CONTROL_NEXT -> if (!mediaPlayback.hasNext) null else {
            { mediaPlayback.next() }
        }
        else -> null
    }

    /**
     * Plays the last radio station with the other recent ones around it, as the wheel's play button
     * does. It stays on the home: the card becomes the station's Now Playing card.
     */
    private fun playLastStation() {
        val queue = RadioQueue.lastPlayed(carContext) ?: return
        if (!mediaPlayback.isConnected) {
            CarToast.makeText(carContext, carContext.getString(R.string.car_iptv_connecting), CarToast.LENGTH_SHORT).show()
            mediaPlayback.connect(onConnected = {
                if (active) {
                    attachSessionListener()
                    playStations(queue)
                }
            })
            return
        }
        playStations(queue)
    }

    private fun playStations(queue: RadioQueue) {
        RadioRepository.RadioHistory.recordPlayback(carContext, queue.stations[queue.startIndex])
        mediaPlayback.playPlaylist(
            queue.stations.map { it.streamUrl }, queue.startIndex, queue.stations.map { it.title },
            artworks = queue.stations.map { it.logo }
        )
    }

    private fun watchSession() {
        if (mediaPlayback.isConnected) {
            attachSessionListener()
        } else {
            mediaPlayback.connect(onConnected = {
                if (active) {
                    attachSessionListener()
                    onSessionChanged()
                }
            })
        }
        handler.postDelayed(sessionTick, SESSION_TICK_MS)
    }

    private fun attachSessionListener() {
        val player = mediaPlayback.player ?: return
        if (sessionPlayer === player) return
        sessionPlayer?.removeListener(sessionListener)
        player.addListener(sessionListener)
        sessionPlayer = player
    }

    private fun unwatchSession() {
        sessionPlayer?.removeListener(sessionListener)
        sessionPlayer = null
        handler.removeCallbacks(sessionTick)
    }

    /** Whether the last paint had a card; it appearing or going changes the layout, not just paint. */
    private var sessionCardShown = false

    private fun onSessionChanged() {
        val hasCard = shownContent().hasContinueWatching
        if (hasCard != sessionCardShown) {
            dashboardLayout = null
            // What just stopped may be the station to offer in its place.
            if (!hasCard) content = content.copy(lastStation = LastStation.read(carContext))
        }
        sessionCardShown = hasCard
        renderMenu()
    }

    private fun sessionActive(): Boolean {
        val player = mediaPlayback.player ?: return false
        return NowPlayingChoice.sessionActive(player.isPlaying, player.mediaItemCount, player.playbackState)
    }

    /** A live stream (no length) with no picture: the radio, as far as the card is concerned. */
    private fun sessionIsLiveAudio(): Boolean {
        val player = mediaPlayback.player ?: return false
        return !mediaPlayback.hasVideo && (player.isCurrentMediaItemLive || player.duration <= 0L)
    }

    private fun sessionUri(): String? = mediaPlayback.currentIndex?.let { mediaPlayback.currentQueueUris().getOrNull(it) }
        ?.takeIf { it.isNotBlank() }

    private fun nowPlayingSource(): NowPlayingChoice.Source = NowPlayingChoice.choose(
        webPlaying = webPlaying() != null,
        bridgeLive = content.continueWatching?.let(::isLive) == true,
        sessionActive = sessionActive(),
        hasSnapshot = content.continueWatching != null
    )

    /** The session's current item as the card draws it. */
    private fun sessionItem(): ContinueItem? = ContinueItem.of(carContext, mediaPlayback)

    /**
     * The card's taps while it shows the car browser's page: the buttons act on the page where it
     * is, and the card itself brings the browser back to the front. Anything else falls through.
     */
    private fun webAction(hit: HomeHit, now: WebNow): (() -> Unit)? = when (hit.region) {
        HomeRegion.CONTINUE -> {
            {
                releaseSurface()
                CarHomeNavigator.open(carContext, screenManager, HomeSection.WEB, ::requestSafety)
            }
        }
        HomeRegion.CONTROL_PLAY -> {
            {
                if (now.status.playing) now.source.pause() else now.source.play()
                readWeb()
            }
        }
        HomeRegion.CONTROL_PREVIOUS -> {
            {
                now.source.seekTo(0L)
                readWeb()
            }
        }
        HomeRegion.CONTROL_NEXT -> if (!content.hasQueue) null else {
            {
                now.source.skipToNext()
                refreshContent()
                readWeb()
            }
        }
        else -> null
    }

    private fun bridgeAction(hit: HomeHit): (() -> Unit)? = when (hit.region) {
        HomeRegion.CONTINUE -> content.continueWatching?.let { item ->
            {
                if (handOverSurface(item.source)) {
                    dev.autobridge.bridge.AutoBridgeSessionManager.resume(carContext, item.snapshot)
                }
            }
        }

        // The buttons act on the live session in place when the card is the one playing; when it is
        // only a resumable snapshot, previous and play resume it, exactly as tapping the card does.
        HomeRegion.CONTROL_PLAY -> content.continueWatching?.let { item ->
            if (isLive(item)) {
                { AutoBridgeSessionManager.togglePlayPause() }
            } else bridgeAction(HomeHit(HomeRegion.CONTINUE))
        }

        HomeRegion.CONTROL_PREVIOUS -> content.continueWatching?.let { item ->
            if (isLive(item)) {
                { AutoBridgeSessionManager.previous() }
            } else bridgeAction(HomeHit(HomeRegion.CONTINUE))
        }

        // Next plays the head of the queue, the same route as a queue tap: there is no other
        // "next" to have (the queue is consumed as it plays).
        HomeRegion.CONTROL_NEXT -> content.queue.firstOrNull()?.let { item ->
            {
                val source = BridgeSource(item.url, item.title, origin = BridgeSource.Origin.QUEUE)
                if (handOverSurface(source)) {
                    AutoBridgeSessionManager.queueRemove(carContext, item.url)
                    AutoBridgeSessionManager.open(carContext, source)
                }
            }
        }

        HomeRegion.VEHICLE -> {
            { openGauges() }
        }

        HomeRegion.LAST_STATION -> {
            { playLastStation() }
        }

        HomeRegion.MENU_MORE -> {
            { openMore() }
        }

        HomeRegion.QUICK_ACCESS -> menuItems.getOrNull(hit.index)?.let { item ->
            {
                val section = item.section
                if (section == null || CarHomeNavigator.leavesScreen(section)) releaseSurface()
                if (section != null) {
                    focusedSection = section
                    CarHomeNavigator.open(carContext, screenManager, section, ::requestSafety)
                } else {
                    item.extension?.action?.invoke()
                }
            }
        }

        HomeRegion.RECENT_HEADER -> {
            {
                releaseSurface()
                CarNavigation.open(screenManager, "CarRecentScreen") { CarRecentScreen(carContext) }
            }
        }

        HomeRegion.RECENT_ITEM -> content.recentlySent.getOrNull(hit.index)?.let { item ->
            { play(BridgeSource(item.url, item.title, origin = BridgeSource.Origin.CAR)) }
        }

        HomeRegion.QUEUE_HEADER -> {
            {
                releaseSurface()
                CarNavigation.open(screenManager, "CarQueueScreen") { CarQueueScreen(carContext) }
            }
        }

        HomeRegion.SCROLL_UP, HomeRegion.SCROLL_DOWN -> null
    }

    /** The card is the session the bridge is playing right now, not just the last one saved. */
    private fun isLive(item: ContinueItem): Boolean {
        val live = AutoBridgeSessionManager.current
        return live.engine != EngineKind.UNSUPPORTED &&
            live.source?.url == item.source.url &&
            live.playback in LIVE_STATES
    }

    /**
     * Repaints the Now Playing card from the car browser's page audio, read from the status the
     * media service already republishes to [WebMediaHub] every second. No WebView probe here: the
     * service owns the single poll, so the page is evaluated once, not twice.
     */
    private fun readWeb() {
        val source = WebMediaHub.source
        val status = WebMediaHub.lastStatus
        val url = source?.pageUrl?.takeIf { it.isNotBlank() }
        updateWeb(if (source != null && status != null && url != null) WebNow(source, url, status) else null)
    }

    private fun updateWeb(next: WebNow?) {
        val hadCard = shownContent().hasContinueWatching
        web = next
        // The card appearing or going changes the layout (card vs. its empty state), not just paint.
        if (shownContent().hasContinueWatching != hadCard) dashboardLayout = null
        renderMenu()
    }

    /**
     * The browser's page, when it is worth a card: playing now, or paused part-way through
     * something with a length or a name. A page that merely has a video element does not count.
     */
    private fun webPlaying(): WebNow? = web?.takeIf {
        val s = it.status
        s.playing || (s.positionMs > 0L && (s.durationMs > 0L || s.hasMetadata))
    }

    private fun webItem(now: WebNow): ContinueItem {
        val s = now.status
        val title = s.title.ifBlank { s.pageTitle }.ifBlank { BridgeSource(now.url).displayHost }
        val source = BridgeSource(now.url, title)
        val artwork = HomeDashboardSource.artwork(now.url).let {
            if (s.artworkUrl.isNotBlank()) it.copy(thumbnailUrl = s.artworkUrl) else it
        }
        return ContinueItem(
            source = source,
            snapshot = BridgeStore.Snapshot(source, EngineKind.BROWSER, s.positionMs, System.currentTimeMillis(), s.durationMs),
            title = title,
            sourceLabel = HomeDashboardSource.label(carContext, now.url),
            artwork = artwork,
            positionMs = s.positionMs,
            durationMs = s.durationMs
        )
    }

    /** What the card shows; [NowPlayingChoice] decides between the browser, the bridge and the session. */
    private fun shownContent(): HomeDashboardContent = when (nowPlayingSource()) {
        NowPlayingChoice.Source.WEB -> content.copy(continueWatching = webItem(webPlaying()!!))
        NowPlayingChoice.Source.SESSION -> sessionItem()?.let { content.copy(continueWatching = it) } ?: liveContent()
        else -> liveContent()
    }

    /** The content to draw, with the live position when the card is the session playing now. */
    private fun liveContent(): HomeDashboardContent {
        val item = content.continueWatching ?: return content
        if (!isLive(item)) return content
        val live = AutoBridgeSessionManager.current
        return content.copy(
            continueWatching = item.copy(
                positionMs = live.positionMs,
                durationMs = if (live.durationMs > 0L) live.durationMs else item.durationMs
            )
        )
    }

    private fun play(source: BridgeSource) {
        if (!handOverSurface(source)) return
        dev.autobridge.bridge.AutoBridgeSessionManager.open(carContext, source)
    }

    /**
     * Gives the surface up for [source], or says no and keeps the home on screen.
     *
     * The router is asked first because a refusal pushes no screen: without this check the home
     * would release its producer, nothing would take it, and the head unit would go black with no
     * way back but the action strip.
     */
    private fun handOverSurface(source: BridgeSource): Boolean {
        val decision = dev.autobridge.bridge.ContentRouter.explain(
            source,
            dev.autobridge.remotestream.RemoteStreamConfig.isAvailable(carContext)
        )
        if (decision.engine == dev.autobridge.bridge.EngineKind.UNSUPPORTED) {
            StructuredLog.w(TAG, "refused ${source.url}: ${decision.reason}")
            CarToast.makeText(
                carContext,
                carContext.getString(
                    decision.error?.messageRes ?: R.string.bridge_error_unsupported
                ),
                CarToast.LENGTH_LONG
            ).show()
            return false
        }
        releaseSurface()
        return true
    }

    /** Re-reads the stores the dashboard draws from; the layout is sized by them, so it goes too. */
    private fun refreshContent() {
        content = HomeDashboardContent.read(carContext)
        menuItems = HomeMenuItem.forHome(extensionEntries, HomeCards.read(carContext))
        refreshVehicle()
        dashboardLayout = null
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        scrollMenuBy(distanceY)
    }

    private fun scrollMenuBy(delta: Float) {
        val layout = dashboardLayout ?: return
        if (!layout.scrollable) return
        scroll = (scroll + delta).coerceIn(0f, layout.maxScroll)
        renderMenu()
    }

    /** The area the menu may use: the host's stable area, else its visible area, else everything. */
    private fun safeArea(): MenuBox {
        val full = Rect(0, 0, surfaceWidth, surfaceHeight)
        val inset = listOfNotNull(stableArea, visibleArea)
            .firstOrNull { !it.isEmpty && full.contains(it) && it.width() > surfaceWidth / 2 && it.height() > surfaceHeight / 2 }
            ?: full
        return MenuBox(inset.left.toFloat(), inset.top.toFloat(), inset.right.toFloat(), inset.bottom.toFloat())
    }

    /**
     * The trip card's place in [safe], which is what the live map leaves when it is on. A column
     * beside that map would squeeze the home, so the card is a band there.
     */
    private fun navSplit(safe: MenuBox): NavSplit {
        val config = NavSettings.current()
        val position = when {
            !Navigation.widgetsOn(config) || !Navigation.state.value.showsTrip -> NavPosition.OFF
            liveMap != null && config.dashboard == NavPosition.LEFT -> NavPosition.TOP
            liveMap != null && config.dashboard == NavPosition.RIGHT -> NavPosition.BOTTOM
            else -> config.dashboard
        }
        return NavSlot.split(
            NavRect(safe.left.toInt(), safe.top.toInt(), safe.width.toInt(), safe.height.toInt()),
            position, NavSize.THIRD
        )
    }

    private fun MenuBox.toNavRect() = NavRect(left.toInt(), top.toInt(), width.toInt(), height.toInt())

    /** The head unit's own density, never the phone's: it decides every dp on this screen. */
    private fun density(): Float = (if (surfaceDpi > 0) surfaceDpi else BASELINE_DPI) / BASELINE_DPI.toFloat()

    private fun renderMenu() {
        val target = surface ?: return
        if (liveMapRetry != null) return
        if (!active || !MirrorSurfaceOwnership.isOwner(this) || !target.isValid) return
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return
        val density = density()
        val shown = shownContent()
        // The live map's own pane wins: one map at a time.
        val mapHome = if (liveMap == null && RouteSettings.current().let { it.mapEnabled && it.mapHome }) {
            MapHomeLayout.of(safeArea(), density, MenuBox(0f, 0f, surfaceWidth.toFloat(), surfaceHeight.toFloat()))
        } else null
        val look = HomeDashboardLook.current().let { if (mapHome != null) it.besideMap() else it }
        if (dashboardLayout?.look != look) dashboardLayout = null
        // With the live map on, the home is laid out in what the map leaves of the same area.
        val home = liveMap?.place(safeArea(), density)?.let { it.home ?: it.map } ?: safeArea()
        // The widget takes its place only while there is a trip to show; the home re-lays beside it.
        // The map home shows the trip over its map instead.
        // Its artwork takes the height a short title leaves, so a new title is a new layout.
        val title = shown.continueWatching?.title
        if (mapHome != null && title != laidOutTitle) dashboardLayout = null
        laidOutTitle = title
        val nav = if (mapHome != null) NavSplit(null, mapHome.home.toNavRect()) else navSplit(home)
        if (nav.rest != navArea) dashboardLayout = null
        navArea = nav.rest
        val layout = dashboardLayout ?: HomeDashboardLayout.compute(
            nav.rest.let { MenuBox(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat()) },
            density, menuItems.map { if (mapHome != null) it.shortTitle(carContext) else it.title(carContext) }, shown,
            dashboardRenderer::measureLabel,
            recentTitle = carContext.getString(R.string.car_home_recent_from_phone),
            queueLabel = dashboardRenderer.queueLink(content.queueTotal),
            look = look,
            showVehicle = showVehicle,
            besideMap = mapHome != null,
            surfaceTop = 0f
        ).also {
            dashboardLayout = it
            scroll = scroll.coerceIn(0f, it.maxScroll)
            StructuredLog.i(
                TAG,
                "layout card=${it.cards.first().width.toInt()}x${it.cards.first().height.toInt()}" +
                    " hero=${it.continueCard != null} recent=${it.recentRows.size}" +
                    " queue=${content.queueTotal} scroll=${it.scrollable}" +
                    " home=${look.homeLayout} text=${look.textScale}"
            )
        }
        // One map at a time: with the live map on, neither of our own small maps is drawn.
        val ownMaps = liveMap == null && mapHome == null
        if (mapHome == null) {
            homeFeed?.picture(0, 0)
            mapPane.forget()
        }
        if (!ownMaps) {
            widgetFeed?.picture(0, 0)
            floatingFeed?.picture(0, 0)
            floatingMap.hide()
        }
        // Not lockHardwareCanvas directly: on some devices it takes the process down a frame
        // later, uncatchably. See [dev.autobridge.display.CarSurfaceCanvas].
        val paint: (android.graphics.Canvas) -> Unit = { canvas ->
            val focused = menuItems.indexOfFirst { it.section != null && it.section == focusedSection }
            val webNow = webPlaying()
            val live = webNow == null && content.continueWatching?.let { isLive(it) } == true
            // The card shows the media session (radio, TV, playlists): its buttons and their state
            // are the session's, not the bridge's, which had the play button read ▶ while it played.
            val session = webNow == null && nowPlayingSource() == NowPlayingChoice.Source.SESSION
            val playing = when {
                webNow != null -> webNow.status.playing
                session -> mediaPlayback.isPlayRequested
                else -> live && AutoBridgeSessionManager.current.isPlaying
            }
            val paused = when {
                webNow != null -> !webNow.status.playing
                session -> !mediaPlayback.isPlayRequested
                else -> live && AutoBridgeSessionManager.current.playback == BridgePlaybackState.PAUSED
            }
            val nextEnabled = if (session) mediaPlayback.hasNext else content.hasQueue
            drawnHeading = PhoneCompass.degrees()
            dashboardRenderer.draw(
                canvas, layout, menuItems, shown,
                HomeDashboardRenderer.State(
                    focused, pressed, scroll, playing, paused, nextEnabled = nextEnabled,
                    status = if (look.systemStatus) SystemStats.read(carContext) else null,
                    vehicle = if (showVehicle) HomeVehicleLine.read(carContext, SystemClock.elapsedRealtime()) else null,
                    heading = drawnHeading
                ),
                thumbnails
            )
            widgetArea = nav.widget ?: mapHome?.picture?.toNavRect()
            var mapInWidget = false
            val rect = nav.widget
            if (rect == null) widgetFeed?.picture(0, 0)
            else {
                // Only the part the card leaves is asked for, so that the vehicle is in the middle of what shows.
                val (over, open) = NavSlot.withMap(rect, 0.45f)
                val picture = if (ownMaps) widgetFeed?.picture(open.width, open.height) else null
                var card: NavRect = rect
                if (picture != null) {
                    mapInWidget = true
                    canvas.drawBitmap(picture, null, Rect(open.left, open.top, open.right, open.bottom), null)
                    card = over
                    val credit = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = look.palette.text
                        textSize = 9 * density
                        setShadowLayer(2 * density, 0f, 0f, look.palette.background)
                    }
                    val room = open.width - 8 * density
                    credit.textSize *= minOf(1f, room / credit.measureText(widgetFeed?.attribution.orEmpty()))
                    canvas.drawText(widgetFeed?.attribution.orEmpty(), open.left + 4 * density, open.bottom - 4 * density, credit)
                }
                navRenderer.draw(
                    canvas, card, Navigation.state.value, NavSettings.current(), NavigationWidget.theme(look),
                    density, NavVariant.DUO
                )
            }
            if (mapHome != null) {
                val trip = NativeNavigation.session.state.value
                val whole = trip.phase == SessionPhase.PREVIEW || homeFeed?.overview?.value == true
                val guiding = trip.guiding && RouteSettings.current().headingUp && !whole
                val over = mapHome.overlay(density, look.textScale)
                homeFeed?.insets = floatArrayOf(0f, over.turn.top - mapHome.picture.top, 0f, OVERVIEW_FOOT * density)
                val (width, height) = MapHomeLayout.pictureSize(mapHome.picture, guiding)
                mapPane.draw(
                    canvas, mapHome, look, density,
                    homeFeed?.picture(width, height), homeFeed?.attribution.orEmpty(),
                    homeFeed?.shown ?: MapPanelFeed.Shown(0f, false)
                )
            }
            val free = safeArea()
            // One small map at a time.
            if (mapInWidget) floatingMap.hide()
            else if (ownMaps) floatingMap.draw(
                canvas, Rect(free.left.toInt(), free.top.toInt(), free.right.toInt(), free.bottom.toInt()),
                density, floatingFeed?.let { it::picture }
            )
        }
        liveMap?.draw(density, look, paint) ?: dev.autobridge.display.CarSurfaceCanvas.draw(carContext, target, paint)
    }

    /** Drops our producer connection to the surface; the host still owns the surface itself. */
    private fun releaseSurface() {
        liveMapRetry?.let(handler::removeCallbacks)
        liveMapRetry = null
        liveMap?.release()
        liveMap = null
        surface?.let { runCatching { it.release() } }
        surface = null
    }

    // --- Host-drawn grid, kept for hosts below Car API 5 and for any later page ---

    /**
     * The grid's running order: the six chosen home cards and the gauges, then what a driver reaches for next.
     *
     * Page one deliberately matches the surface-drawn cards, so a host that falls back to the grid
     * shows the same home. After that [HomeSection]'s own order put Mirror and Quick Launch (APPS)
     * at positions 12 and 13 of 14 — three pages in, on a head unit that fits five tiles a page.
     * They are promoted here rather than by re-ordering the enum, which the phone launcher reads
     * too and where the current order is right.
     */
    private fun gridOrder(): List<HomeSection> {
        val lead = (HomeCards.read(carContext) + listOf(HomeSection.GAUGES, HomeSection.MIRROR, HomeSection.APPS)).distinct()
        return lead + HomeSection.carSections.filterNot { it in lead }
    }

    private fun gridTemplate(): Template {
        val sections = gridOrder()
        // Head units cap grid items (commonly six). One slot on every page but the last is spent on
        // "More", so the whole home fits without a template the host would reject.
        val limit = runCatching {
            carContext.getCarService(androidx.car.app.constraints.ConstraintManager::class.java)
                .getContentLimit(androidx.car.app.constraints.ConstraintManager.CONTENT_LIMIT_TYPE_GRID)
        }.getOrDefault(6).coerceIn(2, 12)
        val pageSize = limit - 1
        val start = (page * pageSize).coerceAtMost(sections.size)
        val visible = sections.drop(start).take(pageSize)
        val hasMore = start + visible.size < sections.size
        val grid = ItemList.Builder()
        visible.forEach { section ->
            grid.addItem(
                GridItem.Builder()
                    .setTitle(section.title(carContext))
                    // IMAGE_TYPE_ICON tells the host to tint the bitmap as a monochrome mask, which
                    // flattens this custom multi-color glyph+card artwork into a blank tinted square.
                    // IMAGE_TYPE_LARGE preserves the actual pixel colors.
                    .setImage(DashboardArtwork.icon(carContext, artwork(section), compact = true), GridItem.IMAGE_TYPE_LARGE)
                    .setOnClickListener { CarHomeNavigator.open(carContext, screenManager, section, ::requestSafety) }
                    .build()
            )
        }
        grid.addItem(
            GridItem.Builder()
                // Always "More": the last page already carries its own Settings tile, and a second
                // tile with the same label going somewhere else is just a trap.
                .setTitle(carContext.getString(R.string.car_home_more))
                .setImage(
                    DashboardArtwork.icon(carContext, DashboardArtwork.Kind.MORE, compact = true),
                    GridItem.IMAGE_TYPE_LARGE
                )
                .setOnClickListener {
                    if (hasMore) screenManager.push(CarHomeDashboardScreen(carContext, page + 1))
                    else openMore()
                }
                .build()
        )
        val template = GridTemplate.Builder().setSingleList(grid.build())
        val title =
            if (page == 0) carContext.getString(R.string.app_name)
            else carContext.getString(R.string.car_home_title_paged, page + 1)
        // Keep the header free of action buttons. Older hosts use the legacy header API.
        if (carContext.carAppApiLevel >= 7) {
            template.setHeader(Header.Builder().setTitle(title)
                .setStartHeaderAction(if (page == 0) Action.APP_ICON else Action.BACK).build())
        } else {
            @Suppress("DEPRECATION")
            template.setTitle(title).setHeaderAction(if (page == 0) Action.APP_ICON else Action.BACK)
        }
        if (carContext.carAppApiLevel >= 8) {
            template.setItemSize(GridTemplate.ITEM_SIZE_SMALL)
                .setItemImageShape(GridTemplate.ITEM_IMAGE_SHAPE_UNSET)
        }
        return template.build()
    }

    private fun artwork(section: HomeSection): DashboardArtwork.Kind =
        when (section) {
            HomeSection.TV -> DashboardArtwork.Kind.TV
            HomeSection.RADIO -> DashboardArtwork.Kind.RADIO
            HomeSection.WEB -> DashboardArtwork.Kind.BROWSER
            HomeSection.YOUTUBE -> DashboardArtwork.Kind.YOUTUBE
            HomeSection.YOUTUBE_MUSIC -> DashboardArtwork.Kind.YOUTUBE_MUSIC
            HomeSection.STREAMING -> DashboardArtwork.Kind.STREAMING
            HomeSection.MAP -> DashboardArtwork.Kind.MAP
            HomeSection.GAUGES -> DashboardArtwork.Kind.GAUGES
            HomeSection.FOLDERS -> DashboardArtwork.Kind.FOLDERS
            HomeSection.FAVORITES -> DashboardArtwork.Kind.FAVORITES
            HomeSection.PLAYLISTS -> DashboardArtwork.Kind.PLAYLISTS
            HomeSection.GALLERY -> DashboardArtwork.Kind.GALLERY
            HomeSection.WEATHER -> DashboardArtwork.Kind.WEATHER
            HomeSection.MIRROR -> DashboardArtwork.Kind.MIRROR
            HomeSection.APPS -> DashboardArtwork.Kind.QUICK_LAUNCH
            HomeSection.REMOTE -> DashboardArtwork.Kind.AGENT
            HomeSection.SETTINGS -> DashboardArtwork.Kind.SETTINGS
        }

    private fun requestSafety() {
        vehicleStateSession.requestPermission { granted ->
            CarToast.makeText(
                carContext,
                carContext.getString(if (granted) R.string.car_home_speed_safety_enabled else R.string.car_home_speed_permission_denied),
                CarToast.LENGTH_SHORT
            ).show()
            invalidate()
        }
    }

    /**
     * Optional "Resume last session": if enabled and a recent activity exists within a freshness
     * window, push its screen on top of Home so the user lands where they left off. Runs once per
     * process launch. It only resumes into existing screens/actions (never fabricates state) and is
     * validated by kind + a timeout, so stale/invalid sessions are ignored.
     */
    private fun maybeResumeLastSession() {
        if (resumedThisLaunch) return
        resumedThisLaunch = true
        if (!dev.autobridge.settings.AppPreferences.resumeLastSession(carContext)) return

        val latest = dev.autobridge.core.state.RecentActivityStore.list(carContext).firstOrNull() ?: return
        val ageMs = System.currentTimeMillis() - latest.timestampMs
        if (latest.timestampMs <= 0L || ageMs > RESUME_MAX_AGE_MS) return

        // Defer to the next frame so Home is the base of the back-stack before the resumed screen.
        carContext.mainExecutor.execute {
            val command = when (latest.kind) {
                dev.autobridge.core.state.RecentActivityStore.Kind.BROWSER ->
                    latest.data?.let {
                        dev.autobridge.agent.AgentCommandRouter.Command(
                            dev.autobridge.agent.AgentCommandRouter.AgentAction.OPEN_URL, it
                        )
                    }
                dev.autobridge.core.state.RecentActivityStore.Kind.MEDIA ->
                    dev.autobridge.agent.AgentCommandRouter.Command(
                        dev.autobridge.agent.AgentCommandRouter.AgentAction.RESUME_MEDIA
                    )
                dev.autobridge.core.state.RecentActivityStore.Kind.MIRROR ->
                    dev.autobridge.agent.AgentCommandRouter.Command(
                        dev.autobridge.agent.AgentCommandRouter.AgentAction.OPEN_MIRROR
                    )
                dev.autobridge.core.state.RecentActivityStore.Kind.AGENT -> null
            } ?: return@execute
            dev.autobridge.agent.AgentCommandRouter.execute(this, carContext, command)
        }
    }

    private companion object {
        /** How often the header's system line redraws; the readings themselves are cached for 1.5 s. */
        const val OVERVIEW_FOR_MS = 15_000L
        /** The trip card and the button under the whole route, in dp. */
        const val OVERVIEW_FOOT = 84f
        private const val STATUS_REFRESH_MS = 2_000L

        /** How often the heading is read, and the turn that is worth a repaint. */
        private const val COMPASS_REFRESH_MS = 250L
        private const val COMPASS_MIN_TURN = 3f
        /** How often the car's readings redraw: a number to glance at, not a live dial. */
        private const val VEHICLE_REFRESH_MS = 1_000L

        const val RESUME_MAX_AGE_MS = 60L * 60L * 1000L // 1 hour freshness window
        @Volatile
        var resumedThisLaunch = false
        const val TAG = "CarHome"
        const val SESSION_TICK_MS = 1_000L
        const val BASELINE_DPI = 160
        const val LIVE_MAP_RETRIES = 5
        const val LIVE_MAP_RETRY_MS = 100L

        /** Session states in which the Now Playing buttons can act on the engine directly. */
        val LIVE_STATES = setOf(BridgePlaybackState.LOADING, BridgePlaybackState.PLAYING, BridgePlaybackState.PAUSED)

        /**
         * Last card the driver opened. Drawn in the focused style when Home comes back, so the
         * driver sees where they were; surface content cannot take real rotary focus.
         */
        var focusedSection: HomeSection? = null
    }
}
