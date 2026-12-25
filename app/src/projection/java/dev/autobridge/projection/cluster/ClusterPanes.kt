package dev.autobridge.projection.cluster

import android.content.Context
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.widget.Toast
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import dev.autobridge.R
import dev.autobridge.aareceiver.DisplayRole
import dev.autobridge.aareceiver.ReceiverSession.TouchAction
import dev.autobridge.car.LiveGauges
import dev.autobridge.display.CarSurfaceCanvas
import dev.autobridge.duoscreen.source.DuoPaneSource
import dev.autobridge.duoscreen.source.DuoPaneSources
import dev.autobridge.media.MediaPlaybackClient
import dev.autobridge.media.VideoSurfaceArbiter
import dev.autobridge.obd.ObdSettings
import dev.autobridge.obd.PhoneCompass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** What a Duo Screen pane can hold on the phone's dual display besides an app. */
internal object ClusterPanes {
    const val MAP = DuoPaneSources.PREFIX + "aa-cluster"
    const val MAIN = DuoPaneSources.PREFIX + "aa-main"
    const val DASHBOARD = DuoPaneSources.PREFIX + "dashboard"
    const val MEDIA = DuoPaneSources.PREFIX + "media"

    val labels = linkedMapOf(
        MAP to R.string.cluster_pane_map, MAIN to R.string.cluster_pane_main,
        DASHBOARD to R.string.cluster_pane_dashboard, MEDIA to R.string.cluster_pane_media,
    )

    fun register(context: Context) {
        val app = context.applicationContext
        DuoPaneSources.register(MAP) { ProjectionPane(context, DisplayRole.CLUSTER) }
        DuoPaneSources.register(MAIN) { ProjectionPane(context, DisplayRole.MAIN) }
        DuoPaneSources.register(DASHBOARD) { DashboardPane(context) }
        DuoPaneSources.register(MEDIA) { MediaPane(context, app) }
    }
}

private fun Context.icon(id: Int): Drawable? = getDrawable(id)

/** One of Android Auto's pictures, decoded straight onto the pane. */
private class ProjectionPane(private val context: Context, private val role: DisplayRole) : DuoPaneSource {
    override val label = context.getString(if (role == DisplayRole.CLUSTER) R.string.cluster_pane_map else R.string.cluster_pane_main)
    override val icon get() = context.icon(if (role == DisplayRole.CLUSTER) R.drawable.ic_menu_map else R.drawable.ic_menu_car_entry)

    private val handler = Handler(Looper.getMainLooper())
    private var scope: CoroutineScope? = null
    private var surface: Surface? = null
    private var host: DuoPaneSource.Host? = null
    private var size = ClusterLink.offeredSize(context, role)
    private var toldReadOnly = false

    override fun attach(surface: Surface, width: Int, height: Int, dpi: Int, host: DuoPaneSource.Host) {
        this.surface = surface
        this.host = host
        host.onContentSize(size.first, size.second)
        scope = MainScope().also { scope ->
            scope.launch(Dispatchers.Main.immediate) {
                ClusterLink.state.collect { state ->
                    host.onNotice(ClusterTexts.status(context, state, role)?.let { DuoPaneSource.Notice(it.title, it.body) })
                }
            }
        }
        bind()
    }

    private fun bind() {
        val target = surface ?: return
        ClusterLink.bind(role, target, this) { width, height ->
            handler.post { size = width to height; host?.onContentSize(width, height) }
        }
    }

    // With nothing to draw on, the pane's queue would fill and hold the decoder up; the phone can
    // stop encoding the map for that time too.
    override fun shown(shown: Boolean) = if (shown) bind() else ClusterLink.unbind(role, this)

    override fun detach() {
        lift()
        ClusterLink.unbind(role, this)
        scope?.cancel()
        scope = null
        host = null
        surface = null
    }

    // --- touch: the main display only ---

    private var fingerX = 0
    private var fingerY = 0
    private var fingerDown = false
    private val idle = Runnable { lift() }

    override fun tap(x: Int, y: Int) {
        val state = ClusterLink.state.value
        if (state.phase == ClusterState.Phase.FAILED) { ClusterLink.retry(); return }
        if (role == DisplayRole.CLUSTER) {
            if (!toldReadOnly) Toast.makeText(context, R.string.cluster_read_only, Toast.LENGTH_SHORT).show()
            toldReadOnly = true
            return
        }
        lift()
        ClusterLink.touch(TouchAction.DOWN, x, y)
        ClusterLink.touch(TouchAction.UP, x, y)
    }

    /** Duo Screen reports a swipe as distances; they become one finger moving from the centre. */
    override fun scroll(dx: Int, dy: Int) {
        if (role == DisplayRole.CLUSTER) return
        val (width, height) = size
        val out = fingerX - dx !in 1 until width - 1 || fingerY - dy !in 1 until height - 1
        if (!fingerDown || out) {
            lift()
            fingerX = width / 2
            fingerY = height / 2
            fingerDown = true
            ClusterLink.touch(TouchAction.DOWN, fingerX, fingerY)
        }
        fingerX = (fingerX - dx).coerceIn(1, width - 2)
        fingerY = (fingerY - dy).coerceIn(1, height - 2)
        ClusterLink.touch(TouchAction.MOVE, fingerX, fingerY)
        handler.removeCallbacks(idle)
        handler.postDelayed(idle, DRAG_IDLE_MS)
    }

    override fun fling(velocityX: Int, velocityY: Int) = lift()

    private fun lift() {
        handler.removeCallbacks(idle)
        if (!fingerDown) return
        fingerDown = false
        ClusterLink.touch(TouchAction.UP, fingerX, fingerY)
    }

    private companion object { const val DRAG_IDLE_MS = 150L }
}

/** The live gauges, drawn by the same code as on the car. A tap turns the page. */
private class DashboardPane(private val context: Context) : DuoPaneSource {
    override val label = context.getString(R.string.cluster_pane_dashboard)
    override val icon get() = context.icon(R.drawable.ic_menu_grid)

    private val handler = Handler(Looper.getMainLooper())
    private val gauges = LiveGauges(context)
    private val area = RectF()
    private var surface: Surface? = null
    private var density = 1f
    private var page = 0

    private val frame = object : Runnable {
        override fun run() {
            surface?.let { target ->
                CarSurfaceCanvas.draw(context, target) { canvas ->
                    val inset = 8f * density
                    area.set(inset, inset, canvas.width - inset, canvas.height - inset)
                    gauges.renderer.draw(canvas, area, gauges.frame(page, density))
                }
            }
            handler.postDelayed(this, FRAME_MS)
        }
    }

    override fun attach(surface: Surface, width: Int, height: Int, dpi: Int, host: DuoPaneSource.Host) {
        this.surface = surface
        density = dpi / 160f
        gauges.connect()
        shown(true)
    }

    override fun resized(width: Int, height: Int, dpi: Int) { density = dpi / 160f }

    override fun shown(shown: Boolean) {
        handler.removeCallbacks(frame)
        if (shown && surface != null) {
            PhoneCompass.start(context, this)
            handler.post(frame)
        } else PhoneCompass.stop(this)
    }

    override fun detach() {
        shown(false)
        surface = null
    }

    override fun tap(x: Int, y: Int) { page = (page + 1) % ObdSettings.pages(context).size }

    private companion object { const val FRAME_MS = 200L }
}

/** AutoBridge's own player: its video on the pane, or what is playing when there is none. */
private class MediaPane(private val context: Context, app: Context) : DuoPaneSource, VideoSurfaceArbiter.PhoneOutput {
    override val label = context.getString(R.string.cluster_pane_media)
    override val icon get() = context.icon(R.drawable.ic_menu_movie)

    private val client = MediaPlaybackClient(app)
    private var surface: Surface? = null
    private var host: DuoPaneSource.Host? = null
    private var visible = true
    private var bound = false

    private val events = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = show()
        override fun onVideoSizeChanged(size: VideoSize) = show()
    }

    override fun attach(surface: Surface, width: Int, height: Int, dpi: Int, host: DuoPaneSource.Host) {
        this.surface = surface
        this.host = host
        VideoSurfaceArbiter.registerPhone(this)
        show()
        client.connect(onConnected = { client.player?.addListener(events); show() }, onError = ::show)
    }

    /** The player has one video output, and a car screen that has it keeps it. */
    private fun show() {
        val target = surface ?: return
        val wants = visible && !VideoSurfaceArbiter.carActive && client.hasVideo
        if (wants != bound) {
            bound = wants
            if (wants) client.player?.setVideoSurface(target) else client.player?.clearVideoSurface(target)
        }
        client.player?.videoSize?.takeIf { wants && it.width > 0 }?.let {
            host?.onContentSize((it.width * it.pixelWidthHeightRatio).toInt(), it.height)
        }
        val title = client.currentTitle
        host?.onNotice(
            when {
                wants -> null
                title == null -> notice(R.string.cluster_media_empty_title, R.string.cluster_media_empty_text)
                else -> DuoPaneSource.Notice(
                    listOfNotNull(title, client.currentArtist).joinToString(" • "),
                    context.getString(if (client.isPlayRequested) R.string.cluster_media_tap_pause else R.string.cluster_media_tap_play)
                )
            }
        )
    }

    private fun notice(title: Int, body: Int) = DuoPaneSource.Notice(context.getString(title), context.getString(body))

    override fun tap(x: Int, y: Int) = if (client.isPlayRequested) client.pause() else client.resume()

    override fun shown(shown: Boolean) { visible = shown; show() }
    override fun onCarClaimed() = show()
    override fun onCarReleased() = show()

    override fun detach() {
        VideoSurfaceArbiter.unregisterPhone(this)
        client.player?.removeListener(events)
        surface?.takeIf { bound }?.let { client.player?.clearVideoSurface(it) }
        bound = false
        client.disconnect()
        surface = null
        host = null
    }
}
