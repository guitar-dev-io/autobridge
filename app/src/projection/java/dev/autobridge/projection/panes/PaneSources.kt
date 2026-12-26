package dev.autobridge.projection.panes

import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import dev.autobridge.R
import dev.autobridge.car.CarThumbnails
import dev.autobridge.car.ContinueItem
import dev.autobridge.car.HomeCards
import dev.autobridge.car.HomeDashboardContent
import dev.autobridge.car.HomeDashboardLayout
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.car.HomeDashboardRenderer
import dev.autobridge.car.HomeMenuItem
import dev.autobridge.car.HomeRegion
import dev.autobridge.car.HomeVehicleLine
import dev.autobridge.car.MenuBox
import dev.autobridge.car.NowPlayingChoice
import dev.autobridge.display.CarSurfaceCanvas
import dev.autobridge.display.SystemStats
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Rect
import dev.autobridge.duoscreen.source.DuoPaneHost
import dev.autobridge.duoscreen.source.DuoPaneSource
import dev.autobridge.duoscreen.source.DuoPaneSources
import dev.autobridge.library.HomeSection
import dev.autobridge.livemap.LiveMapCard
import dev.autobridge.livemap.LiveMapCarActions
import dev.autobridge.livemap.LiveMapFeature
import dev.autobridge.livemap.LiveMapPane
import dev.autobridge.livemap.LiveMapSession
import dev.autobridge.media.MediaPlaybackClient
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * What Multi-app can put in a pane besides an app, while the live map feature is on: the live map,
 * and AutoBridge's own dashboard and media player to go beside it. None of them needs Shizuku,
 * root or ADB, unlike an app pane.
 */
internal object PaneSources {
    /** Opens a home section over Multi-app. Set by the car screen that has a screen stack for it. */
    var openSection: ((HomeSection) -> Unit)? = null

    fun install(context: Context) {
        val app = context.applicationContext
        val all = listOf(LiveMapSource(app), DashboardSource(app), MediaSource(app))
        DuoPaneSources.available = { if (LiveMapFeature.isEnabled(app)) all else emptyList() }
    }
}

/** Google Maps, captured as a single app. Shown only: a tap reaches the controls, never the map. */
private class LiveMapSource(private val context: Context) : DuoPaneSource {
    override val id = DuoPaneSources.idOf("live-map")
    override fun label(): String = context.getString(R.string.live_map_title)
    override fun icon(): Drawable? = paneIcon(context, R.drawable.ic_menu_map)
    override fun open(host: DuoPaneHost): DuoPaneSource.Session = Session(host)

    private inner class Session(private val host: DuoPaneHost) : DuoPaneSource.Session {
        private val card = LiveMapCard(context)
        private val pane = LiveMapPane(context, host.compositor, host.paneId, host.surface, host.rect, host.dpi)
        private val scope = MainScope()
        private var shown = host.rect

        init {
            pane.open()
            scope.launch { LiveMapSession.status.collect { host.redraw() } }
        }

        override fun resize(rect: Rect) = pane.resize(rect)
        override fun setVisible(visible: Boolean) = pane.setVisible(visible)

        override fun drawOver(canvas: Canvas, rect: Rect) {
            shown = rect
            card.draw(canvas, rect.toBox(), LiveMapSession.status.value, null, densityOf(host.dpi), HomeDashboardLook.current())
        }

        override fun tap(x: Int, y: Int) {
            val action = card.hit((shown.left + x).toFloat(), (shown.top + y).toFloat())
            val message = if (action != null) LiveMapCarActions.run(context, action)
            else R.string.live_map_toast_read_only.takeIf { LiveMapSession.status.value.isLive }
            message?.let { host.message(context.getString(it)) }
        }

        override fun close() {
            scope.cancel()
            pane.close()
        }
    }
}

/** The car home's own dashboard, in a pane: cards, the Now Playing card with its buttons, readings. */
private class DashboardSource(private val context: Context) : DuoPaneSource {
    override val id = DuoPaneSources.idOf("dashboard")
    override fun label(): String = context.getString(R.string.live_map_pane_dashboard)
    override fun icon(): Drawable? = paneIcon(context, R.drawable.ic_menu_grid)
    override fun open(host: DuoPaneHost): DuoPaneSource.Session = object : DrawnPane(context, host) {
        private val renderer = HomeDashboardRenderer(context)
        private var layout: HomeDashboardLayout? = null
        private var scroll = 0f

        override val alwaysTicks = true

        override fun paint(canvas: Canvas, width: Int, height: Int, paneDensity: Float, look: HomeDashboardLook) {
            // The home is made for a whole screen: in a narrow pane it is drawn smaller, not cut off.
            val density = minOf(paneDensity, width / MIN_WIDTH_DP)
            val content = HomeDashboardContent(
                continueWatching = sessionItem(context, media)
            )
            val items = items()
            val vehicle = HomeVehicleLine.isWanted(context)
            val placed = HomeDashboardLayout.compute(
                MenuBox(0f, 0f, width.toFloat(), height.toFloat()), density, items.map { it.title(context) }, content,
                renderer::measureLabel,
                recentTitle = context.getString(R.string.car_home_recent_from_phone),
                queueLabel = renderer.queueLink(0),
                look = look,
                showVehicle = vehicle
            )
            layout = placed
            scroll = scroll.coerceIn(0f, placed.maxScroll)
            renderer.draw(
                canvas, placed, items, content,
                HomeDashboardRenderer.State(
                    scroll = scroll,
                    playing = media.isPlayRequested,
                    paused = !media.isPlayRequested,
                    nextEnabled = media.hasNext,
                    status = if (look.systemStatus) SystemStats.read(context) else null,
                    vehicle = if (vehicle) HomeVehicleLine.read(context, SystemClock.elapsedRealtime()) else null
                )
            ) { url -> CarThumbnails.bitmap(context, url) { redraw() } }
        }

        private fun items() = HomeMenuItem.forHome(emptyList(), HomeCards.read(context))

        override fun tap(x: Int, y: Int) {
            val hit = layout?.hit(x.toFloat(), y.toFloat(), scroll) ?: return
            when (hit.region) {
                HomeRegion.CONTINUE, HomeRegion.CONTROL_PLAY -> togglePlay()
                HomeRegion.CONTROL_PREVIOUS -> if (media.hasPrevious) media.previous()
                HomeRegion.CONTROL_NEXT -> if (media.hasNext) media.next()
                HomeRegion.QUICK_ACCESS -> items().getOrNull(hit.index)?.section?.let { PaneSources.openSection?.invoke(it) }
                HomeRegion.SCROLL_UP -> scrollBy(-(layout?.scrollStep ?: 0f))
                HomeRegion.SCROLL_DOWN -> scrollBy(layout?.scrollStep ?: 0f)
                else -> Unit
            }
        }

        override fun scroll(dx: Int, dy: Int) = scrollBy(dy.toFloat())

        private fun scrollBy(delta: Float) {
            scroll = (scroll + delta).coerceIn(0f, layout?.maxScroll ?: 0f)
            redraw()
        }
    }

    private companion object {
        const val MIN_WIDTH_DP = 420f
    }
}

/** What AutoBridge is playing, with its artwork and buttons. */
private class MediaSource(private val context: Context) : DuoPaneSource {
    override val id = DuoPaneSources.idOf("media")
    override fun label(): String = context.getString(R.string.live_map_pane_media)
    override fun icon(): Drawable? = paneIcon(context, R.drawable.ic_browser_music)
    override fun open(host: DuoPaneHost): DuoPaneSource.Session = object : DrawnPane(context, host) {
        private val card = MediaPaneCard(context)

        override fun paint(canvas: Canvas, width: Int, height: Int, density: Float, look: HomeDashboardLook) {
            val item = sessionItem(context, media)
            val art = item?.artwork?.thumbnailUrl?.let { url -> CarThumbnails.bitmap(context, url) { redraw() } }
            card.draw(canvas, width.toFloat(), height.toFloat(), density, look, item, art, media.isPlayRequested, media.hasPrevious, media.hasNext)
        }

        override fun tap(x: Int, y: Int) {
            when (card.hit(x.toFloat(), y.toFloat())) {
                MediaPaneCard.Control.PREVIOUS -> if (media.hasPrevious) media.previous()
                MediaPaneCard.Control.PLAY -> togglePlay()
                MediaPaneCard.Control.NEXT -> if (media.hasNext) media.next()
                null -> Unit
            }
        }
    }
}

/**
 * A pane AutoBridge paints itself, straight into the pane's Surface. It repaints when the player or
 * the look changes and once a second while something on it moves, and not at all while hidden.
 */
private abstract class DrawnPane(private val context: Context, private val host: DuoPaneHost) : DuoPaneSource.Session {
    private companion object {
        const val TICK_MS = 1_000L

        /** The new buffer size reaches the Surface on another thread; this lets it get there. */
        const val RESIZE_SETTLE_MS = 80L
    }

    protected val media = MediaPlaybackClient(context)
    private val handler = Handler(Looper.getMainLooper())
    private var width = host.rect.width
    private var height = host.rect.height
    private var visible = true
    private var closed = false
    private var player: Player? = null
    private var painted: HomeDashboardLook? = null

    /** Whether it has readings that move with nothing playing. */
    protected open val alwaysTicks = false

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = redraw()
    }
    private val tick = object : Runnable {
        override fun run() {
            if (alwaysTicks || media.isPlaying || painted != HomeDashboardLook.current()) redraw()
            handler.postDelayed(this, TICK_MS)
        }
    }

    init {
        media.connect(onConnected = {
            if (!closed) {
                player = media.player?.also { it.addListener(listener) }
                redraw()
            }
        })
        // Not now: a subclass has not been built yet.
        handler.post { redraw() }
        handler.postDelayed(tick, TICK_MS)
    }

    protected abstract fun paint(canvas: Canvas, width: Int, height: Int, density: Float, look: HomeDashboardLook)

    protected fun togglePlay() {
        if (media.isPlayRequested) media.pause() else media.resume()
    }

    protected fun redraw() {
        if (closed || !visible || !host.surface.isValid) return
        val look = HomeDashboardLook.current()
        painted = look
        CarSurfaceCanvas.draw(context, host.surface) { paint(it, width, height, densityOf(host.dpi), look) }
    }

    override fun resize(rect: Rect) {
        if (rect.width == width && rect.height == height) return
        width = rect.width
        height = rect.height
        host.compositor.commitSize(host.paneId, width, height)
        handler.postDelayed({ redraw() }, RESIZE_SETTLE_MS)
    }

    override fun setVisible(visible: Boolean) {
        if (visible == this.visible) return
        this.visible = visible
        handler.removeCallbacks(tick)
        if (visible) {
            redraw()
            handler.postDelayed(tick, TICK_MS)
        }
    }

    override fun close() {
        closed = true
        handler.removeCallbacksAndMessages(null)
        player?.removeListener(listener)
        media.disconnect()
    }
}

private fun densityOf(dpi: Int): Float = (if (dpi > 0) dpi else 160) / 160f

private fun Rect.toBox() = MenuBox(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())

private fun paneIcon(context: Context, id: Int): Drawable? =
    ContextCompat.getDrawable(context, id)?.mutate()?.apply { setTint(HomeDashboardLook.current().accent) }

/** What the shared media session is playing, or null when it has nothing going. */
private fun sessionItem(context: Context, media: MediaPlaybackClient): ContinueItem? {
    val player = media.player ?: return null
    if (!NowPlayingChoice.sessionActive(player.isPlaying, player.mediaItemCount, player.playbackState)) return null
    return ContinueItem.of(context, media)
}
