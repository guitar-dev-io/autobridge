package dev.autobridge.car

import android.graphics.Rect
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
import dev.autobridge.board.BoardAlert
import dev.autobridge.board.BoardAlerts
import dev.autobridge.board.BoardDataReader
import dev.autobridge.board.BoardNowPlaying
import dev.autobridge.board.BoardRect
import dev.autobridge.board.BoardStore
import dev.autobridge.board.BoardWidget
import dev.autobridge.board.NowPlayingButtons
import dev.autobridge.board.WidgetBoard
import dev.autobridge.board.WidgetBoardRenderer
import dev.autobridge.board.WidgetType
import dev.autobridge.bridge.AutoBridgeSessionManager
import dev.autobridge.bridge.BridgeSource
import dev.autobridge.display.CarSurfaceCanvas
import dev.autobridge.library.HomeSection
import dev.autobridge.media.MediaPlaybackClient
import dev.autobridge.media.WebMediaHub
import dev.autobridge.mirror.MirrorSurfaceOwnership
import dev.autobridge.navigation.NavSettings
import dev.autobridge.navigation.Navigation
import dev.autobridge.navigation.NavigationAccess
import dev.autobridge.obd.Gauge
import dev.autobridge.obd.ObdConnection
import dev.autobridge.obd.ObdPermissions
import dev.autobridge.obd.ObdSettings
import dev.autobridge.obd.PhoneCompass
import dev.autobridge.speed.SpeedManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The widgets arranged on the phone, on the car's surface. Arranging stays on the phone: the car
 * only shows the board, and a tap on a widget does what tapping the same thing on the car home
 * does. Everything it opens keeps that screen's own parked and driving rules.
 */
class CarWidgetBoardScreen(
    carContext: CarContext,
    private val requestSafety: () -> Unit
) : Screen(carContext), SurfaceCallback {
    private val appManager = carContext.getCarService(AppManager::class.java)
    private val renderer by lazy { WidgetBoardRenderer(carContext) }
    private val reader = BoardDataReader(carContext)
    private val player = MediaPlaybackClient(carContext)
    private val handler = Handler(Looper.getMainLooper())
    private val scope = MainScope()
    private var watch: Job? = null
    private var speed: SpeedManager.Subscription? = null
    private var board = WidgetBoard()
    private var alertsOn = false
    /** The warnings in the last frame drawn, which is what a tap lands on. */
    private var alerts = emptyList<BoardAlert>()

    private var surface: Surface? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var surfaceDpi = 0
    private var stableArea: Rect? = null
    private var visibleArea: Rect? = null
    private var active = false

    private val frame = object : Runnable {
        override fun run() {
            if (!active) return
            draw()
            handler.postDelayed(this, if (board.widgets.any { it.type in FAST }) FAST_MS else SLOW_MS)
        }
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                active = true
                MirrorSurfaceOwnership.claim(this@CarWidgetBoardScreen)
                appManager.setSurfaceCallback(this@CarWidgetBoardScreen)
                speed = SpeedManager.acquire(carContext)
                if (!player.isConnected) player.connect(onConnected = { if (active) draw() })
                // Emits the current value at once, which loads the board and starts its sources.
                watch = scope.launch { BoardStore.changes.collect { reload() } }
            }

            override fun onStop(owner: LifecycleOwner) {
                active = false
                watch?.cancel()
                speed?.close()
                speed = null
                PhoneCompass.stop(this@CarWidgetBoardScreen)
                handler.removeCallbacksAndMessages(null)
                releaseSurface()
                if (MirrorSurfaceOwnership.release(this@CarWidgetBoardScreen)) appManager.setSurfaceCallback(null)
            }

            override fun onDestroy(owner: LifecycleOwner) {
                player.disconnect()
                scope.cancel()
            }
        })
    }

    private fun reload() {
        ObdSettings.applyProfile(carContext)
        board = BoardStore.read(carContext)
        alertsOn = BoardStore.alerts(carContext)
        reader.invalidate()
        val types = board.widgets.map { it.type }
        if (alertsOn || WidgetType.GAUGE in types || WidgetType.SPEED in types) startObd()
        if (board.widgets.any { it.type == WidgetType.GAUGE && it.param == Gauge.COMPASS.id }) {
            PhoneCompass.start(carContext, this)
        } else {
            PhoneCompass.stop(this)
        }
        if (WidgetType.NAVIGATION in types && NavSettings.current().enabled) NavigationAccess.refresh(carContext)
        handler.removeCallbacks(frame)
        handler.post(frame)
    }

    /** As the gauges screen does: only an adapter already chosen and allowed on the phone. */
    private fun startObd() {
        if (ObdConnection.isRunning) return
        val adapter = ObdSettings.adapter(carContext) ?: return
        if (ObdPermissions.missing(carContext).isNotEmpty()) return
        ObdConnection.start(carContext, adapter, ObdSettings.profile(carContext), ObdConnection.AUTO_GIVE_UP_MS)
    }

    override fun onGetTemplate(): Template = NavigationTemplate.Builder()
        .setActionStrip(
            ActionStrip.Builder()
                .addAction(
                    Action.Builder()
                        .setIcon(CarIcons.of(carContext, R.drawable.ic_car_home))
                        .setOnClickListener { screenManager.popToRoot() }
                        .build()
                )
                .build()
        )
        .build()

    // --- Surface ---

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        val next = surfaceContainer.surface ?: return
        if (next !== surface) releaseSurface()
        surface = next
        surfaceWidth = surfaceContainer.width
        surfaceHeight = surfaceContainer.height
        surfaceDpi = surfaceContainer.dpi
        CarDisplayInfo.record(surfaceWidth, surfaceHeight, surfaceDpi, source = "board")
        draw()
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        if (MirrorSurfaceOwnership.isOwner(this)) releaseSurface()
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

    private fun releaseSurface() {
        surface?.let { runCatching { it.release() } }
        surface = null
    }

    private val density: Float get() = (if (surfaceDpi > 0) surfaceDpi else 160) / 160f

    /** The host's stable area, else its visible area, else the whole surface. */
    private fun area(): BoardRect {
        val full = Rect(0, 0, surfaceWidth, surfaceHeight)
        val r = listOfNotNull(stableArea, visibleArea)
            .firstOrNull { !it.isEmpty && full.contains(it) && it.width() > surfaceWidth / 2 && it.height() > surfaceHeight / 2 }
            ?: full
        return BoardRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())
    }

    private fun draw() {
        val target = surface ?: return
        if (!active || !MirrorSurfaceOwnership.isOwner(this) || !target.isValid) return
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return
        val data = reader.read(
            board, nowPlaying(), PhoneCompass.addTo(ObdConnection.telemetry.value),
            SpeedManager.speed.value.takeIf { it.valid }?.kmh, alertsOn
        )
        alerts = data.alerts
        val shown = WidgetBoardRenderer.Frame(
            board, data, HomeDashboardLook.current(), ObdSettings.style(carContext), density,
            carContext.getString(R.string.board_empty_car)
        )
        CarSurfaceCanvas.draw(carContext, target) { canvas -> renderer.draw(canvas, area(), shown) }
    }

    // --- Now Playing ---

    /** The player the car home's card would show, in the same order ([NowPlayingChoice]). */
    private class Playing(
        val shown: BoardNowPlaying,
        val previous: () -> Unit,
        val toggle: () -> Unit,
        val next: () -> Unit,
        val open: () -> Unit
    )

    private fun playing(): Playing? {
        val web = WebMediaHub.source
        val status = WebMediaHub.lastStatus
        val bridge = AutoBridgeSessionManager.current
        val session = player.player
        val webPlaying = web != null && status != null &&
            (status.playing || (status.positionMs > 0L && (status.durationMs > 0L || status.hasMetadata)))
        val choice = NowPlayingChoice.choose(
            webPlaying = webPlaying,
            bridgeLive = bridge.source != null && !bridge.isIdle,
            sessionActive = session != null &&
                NowPlayingChoice.sessionActive(session.isPlaying, session.mediaItemCount, session.playbackState),
            hasSnapshot = false
        )
        return when (choice) {
            NowPlayingChoice.Source.WEB -> {
                if (web == null || status == null) return null
                Playing(
                    BoardNowPlaying(
                        status.title.ifBlank { status.pageTitle }, status.artist, status.playing,
                        hasPrevious = true, hasNext = true
                    ),
                    previous = { web.seekTo(0L) },
                    toggle = { if (status.playing) web.pause() else web.play() },
                    next = { web.skipToNext() },
                    open = { openSection(HomeSection.WEB) }
                )
            }
            NowPlayingChoice.Source.BRIDGE_LIVE -> {
                val source: BridgeSource = bridge.source ?: return null
                Playing(
                    BoardNowPlaying(source.displayTitle, source.displayHost, bridge.isPlaying, hasPrevious = true, hasNext = bridge.queueSize > 0),
                    previous = { AutoBridgeSessionManager.previous() },
                    toggle = { AutoBridgeSessionManager.togglePlayPause() },
                    next = { AutoBridgeSessionManager.next(carContext) },
                    open = {
                        leaving()
                        CarNavigation.open(screenManager, "CarBridgePlayerScreen") {
                            dev.autobridge.bridge.CarBridgePlayerScreen(carContext)
                        }
                    }
                )
            }
            NowPlayingChoice.Source.SESSION -> Playing(
                BoardNowPlaying(
                    player.currentTitle.orEmpty(), player.currentArtist.orEmpty(), player.isPlayRequested,
                    player.hasPrevious, player.hasNext
                ),
                previous = { player.previous() },
                toggle = { if (player.isPlayRequested) player.pause() else player.resume() },
                next = { player.next() },
                open = {
                    leaving()
                    CarNavigation.open(screenManager, "CarNowPlayingScreen") { CarNowPlayingScreen(carContext) }
                }
            )
            else -> null
        }
    }

    private fun nowPlaying(): BoardNowPlaying? =
        if (board.widgets.any { it.type == WidgetType.NOW_PLAYING }) playing()?.shown else null

    // --- Taps ---

    override fun onClick(x: Float, y: Float) {
        if (!active || !MirrorSurfaceOwnership.isOwner(this)) return
        val (banner, area) = BoardAlerts.split(area(), density, alerts.isNotEmpty())
        if (banner?.contains(x, y) == true) {
            return if (alerts.first().gauge != null) open("CarGaugesScreen") { CarGaugesScreen(carContext) }
            else open("CarMaintenanceScreen") { CarMaintenanceScreen(carContext) }
        }
        val widget = board.widgets.firstOrNull { WidgetBoard.rect(area, it).contains(x, y) } ?: return
        tap(widget, renderer.card(WidgetBoard.rect(area, widget), density), x, y)
    }

    private fun tap(widget: BoardWidget, card: BoardRect, x: Float, y: Float) {
        when (widget.type) {
            WidgetType.NOW_PLAYING -> {
                val playing = playing() ?: return openSection(HomeSection.RADIO)
                val button = NowPlayingButtons.rects(card, density).entries.firstOrNull { it.value.contains(x, y) }?.key
                when (button) {
                    NowPlayingButtons.Button.PREVIOUS -> if (playing.shown.hasPrevious) playing.previous()
                    NowPlayingButtons.Button.PLAY -> playing.toggle()
                    NowPlayingButtons.Button.NEXT -> if (playing.shown.hasNext) playing.next()
                    null -> return playing.open()
                }
                draw()
            }
            WidgetType.NAVIGATION ->
                if (!Navigation.widgetsOn(NavSettings.current())) {
                    CarToast.makeText(carContext, carContext.getString(R.string.board_navigation_off), CarToast.LENGTH_LONG).show()
                } else {
                    open("CarNavWidgetScreen") { CarNavWidgetScreen(carContext) }
                }
            WidgetType.SPEED, WidgetType.GAUGE -> open("CarGaugesScreen") { CarGaugesScreen(carContext) }
            WidgetType.WEATHER -> openSection(HomeSection.WEATHER)
            WidgetType.TRIP -> open("CarTripScreen") { CarTripScreen(carContext) }
            WidgetType.PARKING -> open("CarParkingScreen") { CarParkingScreen(carContext) }
            WidgetType.FUEL -> open("CarFuelScreen") { CarFuelScreen(carContext) }
            WidgetType.MAINTENANCE -> open("CarMaintenanceScreen") { CarMaintenanceScreen(carContext) }
            WidgetType.SHORTCUT -> WidgetBoardRenderer.section(widget.param)?.let(::openSection)
            WidgetType.CLOCK, WidgetType.SYSTEM -> Unit
        }
    }

    /** The screens opened from here take the surface over, so this one lets go of it first. */
    private fun leaving() = releaseSurface()

    private fun open(marker: String, create: () -> Screen) {
        leaving()
        CarNavigation.open(screenManager, marker, create)
    }

    private fun openSection(section: HomeSection) {
        leaving()
        CarHomeNavigator.open(carContext, screenManager, section, requestSafety)
    }

    private companion object {
        val FAST = setOf(WidgetType.GAUGE, WidgetType.SPEED)
        const val FAST_MS = 200L
        const val SLOW_MS = 1_000L
    }
}
