package dev.autobridge.livemap

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import dev.autobridge.duoscreen.render.ContentFit
import dev.autobridge.logging.StructuredLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * One consented capture of the user's map app, handed to whichever screen shows it.
 *
 * Android 14 allows a consent to make exactly one [VirtualDisplay], so it is made once and then only
 * resized and pointed at another Surface as screens come and go; with nobody showing it the display
 * has no Surface and Android stops copying the window at all. Main thread only.
 */
object LiveMapSession {
    private const val TAG = "LiveMap"
    private const val WATCH_MS = 2_000L

    /** A screen that can show the map. */
    interface Output {
        /** The car outranks the phone's preview; see [LiveMapOutputs]. */
        val priority: Int
        val boxWidth: Int
        val boxHeight: Int
        val dpi: Int

        /**
         * Where to draw a [width] x [height] picture; null when it cannot be shown now. The Surface
         * must already have that buffer size: Android reads it once, when the display is resized, to
         * decide how large to draw the app, and does not look again if the Surface follows later.
         * An output that needs time to get there returns null and calls [update] when it has.
         */
        fun surface(width: Int, height: Int): Surface?

        /** Whether this output has the picture now. */
        fun onShown(shown: Boolean) {}
    }

    const val PRIORITY_PHONE = 0
    const val PRIORITY_CAR = 1

    private val main = Handler(Looper.getMainLooper())
    private val _status = MutableStateFlow(
        LiveMapStatus(if (LiveMapFeature.isSupported) LiveMapState.DISCONNECTED else LiveMapState.UNSUPPORTED)
    )
    val status: StateFlow<LiveMapStatus> = _status

    private val outputs = LiveMapOutputs<Output> { it.priority }
    private var shownOn: Output? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null

    /** The display's size now, so an unchanged one is not resized (each resize restarts the copy). */
    private var size = Triple(0, 0, 0)

    /** When the last picture was drawn, or the wait for one began. */
    @Volatile private var lastPictureMs = 0L

    /** How long the screen showing the map has gone without a new picture. */
    internal val quietMs: Long get() = SystemClock.elapsedRealtime() - lastPictureMs

    private val watch = object : Runnable {
        override fun run() {
            if (display == null || shownOn == null) return
            _status.value = _status.value.quietFor(quietMs)
            main.postDelayed(this, WATCH_MS)
        }
    }

    /** An output drew a new picture. Any thread. */
    fun pictureArrived() {
        lastPictureMs = SystemClock.elapsedRealtime()
    }

    internal fun requested() {
        _status.value = _status.value.requested()
    }

    internal fun failed(error: LiveMapError) {
        StructuredLog.w(TAG, "capture failed: $error")
        _status.value = _status.value.failed(error)
    }

    /** Starts on a fresh [mediaProjection]; false when Android gives it no display. */
    internal fun begin(context: Context, mediaProjection: MediaProjection): Boolean {
        release()
        val metrics = context.resources.displayMetrics
        mediaProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onCapturedContentResize(width: Int, height: Int) {
                if (projection !== mediaProjection) return
                StructuredLog.i(TAG, "content ${width}x$height")
                _status.value = _status.value.resized(width, height)
                route()
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                if (projection !== mediaProjection) return
                StructuredLog.i(TAG, "content visible=$isVisible")
                _status.value = _status.value.visibility(isVisible)
            }
        }, main)
        projection = mediaProjection
        val output = outputs.current
        val (width, height) = ContentFit.buffer(
            metrics.widthPixels, metrics.heightPixels,
            output?.boxWidth ?: metrics.widthPixels, output?.boxHeight ?: metrics.heightPixels
        )
        val dpi = output?.dpi ?: metrics.densityDpi
        display = runCatching {
            mediaProjection.createVirtualDisplay(
                "AutoBridgeLiveMap", width, height, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, output?.surface(width, height), null, main
            )
        }.onFailure { StructuredLog.e(TAG, "createVirtualDisplay failed: $it") }.getOrNull()
        if (display == null) {
            release()
            return false
        }
        size = Triple(width, height, dpi)
        show(output)
        return true
    }

    /** Lets go of the display; the projection itself belongs to [LiveMapService]. */
    internal fun release() {
        show(null)
        runCatching { display?.release() }
        display = null
        projection = null
        size = Triple(0, 0, 0)
    }

    internal fun ended() {
        release()
        _status.value = _status.value.stopped()
    }

    fun attach(output: Output) {
        outputs.add(output)
        route()
    }

    /** The output's box changed (a widget expanded, a split seam moved), or its Surface is ready. */
    fun update(output: Output) {
        if (output === outputs.current) route()
    }

    /** Must run before the output's Surface goes, so the display never draws into a dead one. */
    fun detach(output: Output) {
        if (!outputs.remove(output)) return
        route()
    }

    /** Points the display at the output that should have it, at the size that output needs. */
    private fun route() {
        val live = display ?: return
        val output = outputs.current
        val status = _status.value
        if (output == null) {
            runCatching { live.surface = null }
            show(null)
            return
        }
        val (width, height) = if (status.contentWidth > 0) {
            ContentFit.buffer(status.contentWidth, status.contentHeight, output.boxWidth, output.boxHeight)
        } else size.first to size.second
        val surface = output.surface(width, height)
        val next = Triple(width, height, output.dpi)
        runCatching {
            if (next != size) {
                live.resize(width, height, output.dpi)
                size = next
            }
            if (live.surface !== surface) live.surface = surface
        }.onFailure { StructuredLog.w(TAG, "display update failed: $it") }
        show(output.takeIf { surface != null })
    }

    private fun show(output: Output?) {
        val before = shownOn
        if (before === output) return
        shownOn = output
        before?.onShown(false)
        output?.onShown(true)
        main.removeCallbacks(watch)
        if (output != null) {
            pictureArrived()
            watch.run()
        }
    }
}
