package dev.autobridge.legacylink

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.bridge.BridgeSource
import dev.autobridge.bridge.ContentRouter
import dev.autobridge.bridge.EngineKind
import dev.autobridge.browser.BrowserActivity
import dev.autobridge.car.CarThumbnails
import dev.autobridge.car.ContinueItem
import dev.autobridge.car.HomeCards
import dev.autobridge.car.HomeDashboardContent
import dev.autobridge.car.HomeDashboardLayout
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.car.HomeDashboardRenderer
import dev.autobridge.car.HomeDashboardTheme
import dev.autobridge.car.HomeHit
import dev.autobridge.car.HomeMenuItem
import dev.autobridge.car.HomeRegion
import dev.autobridge.car.HomeVehicleLine
import dev.autobridge.car.MenuBox
import dev.autobridge.library.HomeSection
import dev.autobridge.library.LibraryActivity
import dev.autobridge.library.PlayerActivity
import dev.autobridge.library.RadioPlayerActivity
import dev.autobridge.media.MediaPlaybackClient
import dev.autobridge.navigation.route.NativeNavigationActivity
import dev.autobridge.obd.ObdGaugesActivity
import dev.autobridge.radio.RadioQueue
import dev.autobridge.radio.RadioRepository
import dev.autobridge.settings.AppearanceStore
import dev.autobridge.weather.WeatherActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The car home on the legacy display, drawn by the same [HomeDashboardRenderer] with the same
 * [HomeDashboardLayout], cards and look as on Android Auto, so every theme and layout choice applies
 * here without a second copy. Taps come from [MotionEvent]s instead of a car host's SurfaceCallback,
 * and open the phone's own screens on this display instead of car templates.
 *
 * It draws only when something changed, plus once a second while media is loaded.
 */
@SuppressLint("ViewConstructor")
internal class LegacyHomeView(
    context: Context,
    private val density: Float,
    private val safeX: Int,
    private val safeY: Int,
    private val canOpenScreens: Boolean,
) : View(context) {
    private val renderer = HomeDashboardRenderer(context)
    private val playback = MediaPlaybackClient(context)
    private val handler = Handler(Looper.getMainLooper())
    private val scope = MainScope()
    private var watch: Job? = null

    private var content = HomeDashboardContent()
    private var items: List<HomeMenuItem> = emptyList()
    private var showVehicle = false
    private var homeLayout: HomeDashboardLayout? = null
    private var hadCard = false
    private var scroll = 0f
    private var pressed: HomeHit? = null

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            tap(e.x, e.y)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            scrollBy(distanceY)
            return true
        }
    })

    fun start() {
        refresh()
        watch?.cancel()
        watch = scope.launch {
            launch { AppearanceStore.spec.collect { invalidate() } }
            launch { HomeCards.changes.collect { refresh() } }
            while (isActive) {
                delay(TICK_MS)
                LegacyStats.sample()
                if (playback.player?.isPlaying == true || showVehicle) invalidate()
                if ((sessionItem() != null || content.hasContinueWatching) != hadCard) {
                    homeLayout = null
                    invalidate()
                }
            }
        }
        if (!playback.isConnected) playback.connect(onConnected = { invalidate() })
    }

    fun stop() {
        watch?.cancel()
        watch = null
        handler.removeCallbacksAndMessages(null)
        pressed = null
    }

    fun release() {
        stop()
        playback.disconnect()
    }

    private fun refresh() {
        content = HomeDashboardContent.read(context)
        // The flavor's extra cards (Multi-app, Desktop browser) act through car screens, so they stay
        // on Android Auto.
        // No More list here, so the browser keeps a card although the car home's default moved it there.
        items = HomeMenuItem.forHome(emptyList(), (HomeCards.read(context) + HomeSection.WEB).distinct())
        showVehicle = HomeVehicleLine.isWanted(context)
        homeLayout = null
        invalidate()
    }

    private fun sessionItem(): ContinueItem? {
        val player = playback.player ?: return null
        if (player.mediaItemCount == 0) return null
        return ContinueItem.of(context, playback)
    }

    private fun shown(): HomeDashboardContent = sessionItem()?.let { content.copy(continueWatching = it) } ?: content

    private fun layout(shown: HomeDashboardContent): HomeDashboardLayout? {
        if (width <= 0 || height <= 0) return null
        val look = HomeDashboardLook.current()
        homeLayout?.takeIf { it.look == look && hadCard == shown.hasContinueWatching }?.let { return it }
        hadCard = shown.hasContinueWatching
        return HomeDashboardLayout.compute(
            MenuBox(safeX.toFloat(), safeY.toFloat(), (width - safeX).toFloat(), (height - safeY).toFloat()),
            density, items.map { it.title(context) }, shown, renderer::measureLabel,
            recentTitle = context.getString(R.string.car_home_recent_from_phone),
            queueLabel = renderer.queueLink(shown.queueTotal),
            look = look,
            showVehicle = showVehicle,
        ).also {
            homeLayout = it
            scroll = scroll.coerceIn(0f, it.maxScroll)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        homeLayout = null
    }

    override fun onDraw(canvas: Canvas) {
        val started = System.nanoTime()
        val shown = shown()
        val layout = layout(shown) ?: return
        val playing = playback.player?.isPlaying == true
        renderer.draw(
            canvas, layout, items, shown,
            HomeDashboardRenderer.State(
                pressed = pressed,
                scroll = scroll,
                playing = playing,
                paused = sessionItem() != null && !playing,
                nextEnabled = playback.hasNext || shown.hasQueue,
                vehicle = if (showVehicle) HomeVehicleLine.read(context, System.currentTimeMillis()) else null,
            ),
        ) { url -> CarThumbnails.bitmap(context, url) { invalidate() } }
        LegacyStats.frame(System.nanoTime() - started)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean = gestures.onTouchEvent(event)

    private fun scrollBy(delta: Float) {
        val layout = homeLayout ?: return
        if (!layout.scrollable) return
        scroll = (scroll + delta).coerceIn(0f, layout.maxScroll)
        invalidate()
    }

    private fun tap(x: Float, y: Float) {
        val layout = homeLayout ?: return
        val hit = layout.hit(x, y, scroll) ?: return
        when (hit.region) {
            HomeRegion.SCROLL_UP -> return scrollBy(-layout.scrollStep)
            HomeRegion.SCROLL_DOWN -> return scrollBy(layout.scrollStep)
            else -> Unit
        }
        pressed = hit
        invalidate()
        handler.postDelayed({
            pressed = null
            act(hit)
            invalidate()
        }, HomeDashboardTheme.PRESS_FEEDBACK_MS)
    }

    private fun act(hit: HomeHit) {
        val session = sessionItem()
        when (hit.region) {
            HomeRegion.QUICK_ACCESS -> items.getOrNull(hit.index)?.section?.let(::openSection)
            HomeRegion.CONTINUE -> when {
                session == null -> content.continueWatching?.let { open(it.source) }
                playback.hasVideo -> open(session.source)
                else -> launch(RadioPlayerActivity.intent(context))
            }
            HomeRegion.CONTROL_PLAY ->
                if (session == null) content.continueWatching?.let { open(it.source) }
                else if (playback.isPlayRequested) playback.pause() else playback.resume()
            HomeRegion.CONTROL_PREVIOUS ->
                if (session == null) content.continueWatching?.let { open(it.source) } else playback.previous()
            HomeRegion.CONTROL_NEXT ->
                if (session != null && playback.hasNext) playback.next()
                else content.queue.firstOrNull()?.let { open(BridgeSource(it.url, it.title)) }
            HomeRegion.VEHICLE -> launch(Intent(context, ObdGaugesActivity::class.java))
            HomeRegion.LAST_STATION -> playLastStation()
            HomeRegion.RECENT_ITEM -> content.recentlySent.getOrNull(hit.index)?.let { open(BridgeSource(it.url, it.title)) }
            HomeRegion.RECENT_HEADER, HomeRegion.QUEUE_HEADER -> notAvailable()
            // MENU_MORE belongs to the map home, which only the Android Auto screen has.
            HomeRegion.SCROLL_UP, HomeRegion.SCROLL_DOWN, HomeRegion.MENU_MORE -> Unit
        }
    }

    private fun openSection(section: HomeSection) {
        val library = section.librarySection
        val web = section.webUrl
        when {
            library != null -> launch(LibraryActivity.intent(context, library))
            web != null -> launch(browser(web))
            section == HomeSection.WEB -> launch(Intent(context, BrowserActivity::class.java))
            section == HomeSection.MAP -> launch(NativeNavigationActivity.openMap(context))
            section == HomeSection.GAUGES -> launch(Intent(context, ObdGaugesActivity::class.java))
            section == HomeSection.WEATHER -> launch(WeatherActivity.intent(context))
            // Mirroring, Quick Apps, Remote and Settings belong to the phone or to Android Auto.
            else -> notAvailable()
        }
    }

    private fun browser(url: String) = Intent(context, BrowserActivity::class.java)
        .setAction(Intent.ACTION_VIEW).setData(android.net.Uri.parse(url))

    /** Through the same router as every other send, so a refusal here is a refusal there too. */
    private fun open(source: BridgeSource) {
        when (ContentRouter.explain(source, false).engine) {
            EngineKind.NATIVE -> launch(PlayerActivity.intent(context, source.url, source.displayTitle))
            EngineKind.BROWSER -> launch(browser(source.url))
            else -> notAvailable()
        }
    }

    private fun playLastStation() {
        val queue = RadioQueue.lastPlayed(context) ?: return
        if (!playback.isConnected) return
        RadioRepository.RadioHistory.recordPlayback(context, queue.stations[queue.startIndex])
        playback.playPlaylist(
            queue.stations.map { it.streamUrl }, queue.startIndex, queue.stations.map { it.title },
            artworks = queue.stations.map { it.logo },
        )
    }

    /** Opens one of AutoBridge's screens on top of this window, on the same display. */
    private fun launch(intent: Intent) {
        val activity = context as? Activity
        if (!canOpenScreens || activity == null) return notAvailable()
        runCatching { activity.startActivity(intent) }.onFailure { notAvailable() }
    }

    private fun notAvailable() {
        Toast.makeText(context, R.string.legacy_not_available, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val TICK_MS = 1_000L
    }
}
