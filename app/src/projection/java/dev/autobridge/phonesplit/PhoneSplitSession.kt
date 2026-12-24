package dev.autobridge.phonesplit

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.Surface
import androidx.core.graphics.withTranslation
import dev.autobridge.browser.CarWebRenderer
import dev.autobridge.duoscreen.layout.DuoScreenLayout
import dev.autobridge.duoscreen.render.DuoScreenCompositor
import dev.autobridge.input.DisplayTransform
import dev.autobridge.input.TouchRouter
import dev.autobridge.logging.StructuredLog
import dev.autobridge.mirror.MirrorCoordinator
import dev.autobridge.profile.ActiveCarProfile

/**
 * The two panes of Phone split on one car surface: the phone's screen from the existing mirror
 * ([MirrorCoordinator]) and the existing car browser ([CarWebRenderer]), put together by Duo
 * Screen's compositor. Each source is given its pane's own Surface and believes that is the car
 * screen, so neither needed changing.
 *
 * No virtual display is created for another app and nothing is injected with elevated rights: the
 * phone's screen comes from the consented MediaProjection, and touches on it go through whichever
 * input backend the mirror already uses (the accessibility service, normally).
 *
 * [start] and [stop] pair up with the car surface; [stop] gives back everything drawn, while the
 * projection consent and the web page live on in their own owners. Main thread only.
 */
class PhoneSplitSession(private val context: Context, private val web: CarWebRenderer) {
    private companion object {
        const val TAG = "PHONE_SPLIT"
        const val MIN_AREA_PX = 200
        const val FOCUS_EDGE_PX = 4f
        const val FLING_DIVISOR = 8f
    }

    private var compositor: DuoScreenCompositor? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var dpi = 0
    private var visible: Rect? = null
    private var area = Rect()
    private var layout = PhoneSplitLayout.HALF
    private var swapped = false
    private var message: String? = null

    /** The panes on screen now. */
    var rects: Map<PhoneSplitPane, DuoScreenLayout.Rect> = emptyMap()
        private set

    /**
     * The pane the last tap landed in. Android Auto reports a scroll as a distance with no
     * position, so scrolling goes to this pane; its edge is marked so the driver can tell.
     */
    var focused = PhoneSplitPane.WEB
        private set

    val isRunning: Boolean get() = compositor != null

    fun start(surface: Surface, width: Int, height: Int, densityDpi: Int, layout: PhoneSplitLayout, swapped: Boolean): Boolean {
        stop()
        val created = DuoScreenCompositor()
        if (!created.attachBlocking(surface, width, height)) {
            StructuredLog.e(TAG, "compositor refused surface ${width}x$height")
            return false
        }
        compositor = created
        surfaceWidth = width
        surfaceHeight = height
        dpi = densityDpi
        this.layout = layout
        this.swapped = swapped
        applyArea()
        fit()
        StructuredLog.i(TAG, "started ${width}x$height layout=$layout swapped=$swapped")
        return true
    }

    /** Takes both sources off their panes and frees the GL side. Safe to call twice. */
    fun stop() {
        val running = compositor ?: return
        compositor = null
        rects.keys.forEach(::detach)
        rects = emptyMap()
        running.stopBlocking()
        StructuredLog.i(TAG, "stopped")
    }

    /** [stop], for good: the browser outlives this session and remembers its area, so it gets the car's back. */
    fun release() {
        stop()
        if (!area.isEmpty) web.setStableArea(area)
    }

    fun setLayout(layout: PhoneSplitLayout, swapped: Boolean) {
        this.layout = layout
        this.swapped = swapped
        fit()
    }

    /** The part of the surface the car leaves uncovered; slivers are transitions and are ignored. */
    fun setVisibleArea(rect: Rect) {
        if (rect.width() < MIN_AREA_PX || rect.height() < MIN_AREA_PX || rect == visible) return
        visible = Rect(rect)
        if (!isRunning) return
        applyArea()
        fit()
    }

    /** Text shown over the phone pane while it has no picture; null shows the pane itself. */
    fun setMessage(text: String?) {
        if (message == text) return
        message = text
        paintOverlay()
    }

    private fun applyArea() {
        val whole = Rect(0, 0, surfaceWidth, surfaceHeight)
        val clipped = visible?.let(::Rect)?.takeIf { it.intersect(whole) && it.width() >= MIN_AREA_PX && it.height() >= MIN_AREA_PX }
        area = clipped ?: whole
        compositor?.setContentArea(area.left, area.top, area.width(), area.height())
    }

    /** Re-attaches only the panes whose place changed in size; one that only moved keeps its source. */
    private fun fit() {
        val target = compositor ?: return
        val old = rects
        val next = PhoneSplitGeometry.rects(layout, swapped, area.width(), area.height())
        val kept = next.filter { (pane, rect) -> old[pane]?.let { it.width == rect.width && it.height == rect.height } == true }
        // The source lets go before its Surface is freed.
        (old.keys - kept.keys).forEach { pane ->
            detach(pane)
            target.removePane(pane.ordinal)
        }
        rects = next
        next.forEach { (pane, rect) ->
            if (pane in kept) target.setRect(pane.ordinal, rect) else attach(target, pane, rect)
        }
        if (focused !in next) focused = next.keys.firstOrNull() ?: PhoneSplitPane.WEB
        paintOverlay()
    }

    private fun attach(target: DuoScreenCompositor, pane: PhoneSplitPane, rect: DuoScreenLayout.Rect) {
        val surface = target.addPaneBlocking(pane.ordinal, rect)
        if (surface == null) {
            StructuredLog.e(TAG, "no surface for $pane")
            return
        }
        when (pane) {
            PhoneSplitPane.PHONE_APP -> {
                // Insets and visible bounds describe the whole car surface; inside a pane the
                // picture and the touches both use the pane's full size.
                DisplayTransform.resetSurfaceState()
                DisplayTransform.setTouchOffsets(ActiveCarProfile.touchOffsetX, ActiveCarProfile.touchOffsetY)
                val attached = MirrorCoordinator.attachCarSurface(surface, rect.width, rect.height, dpi)
                StructuredLog.i(TAG, "phone pane ${rect.width}x${rect.height} attached=$attached")
            }
            PhoneSplitPane.WEB -> {
                web.setStableArea(Rect(0, 0, rect.width, rect.height))
                web.start(surface, rect.width, rect.height, dpi)
            }
        }
    }

    private fun detach(pane: PhoneSplitPane) {
        when (pane) {
            PhoneSplitPane.PHONE_APP -> {
                MirrorCoordinator.detachCarSurface(null)
                DisplayTransform.resetSurfaceState()
            }
            PhoneSplitPane.WEB -> {
                web.closeKeyboard()
                web.stop()
            }
        }
    }

    // ------------------------------------------------------------------ input, in surface pixels

    /** The pane under a point of the car surface, with the point in the pane's own pixels. */
    fun hit(x: Float, y: Float): PhoneSplitGeometry.Hit? =
        PhoneSplitGeometry.hit(rects, x - area.left, y - area.top)

    /** Focuses the pane under the tap and taps it. False only when the phone pane has no way in. */
    fun tap(x: Float, y: Float): Boolean {
        val hit = hit(x, y) ?: return true
        focus(hit.pane)
        val rect = rects.getValue(hit.pane)
        return when (hit.pane) {
            PhoneSplitPane.WEB -> { web.onSurfaceClick(hit.x, hit.y); true }
            PhoneSplitPane.PHONE_APP ->
                // A tap on the black bars beside the phone's picture is not a failure to report.
                TouchRouter.availableCapabilities().isNotEmpty().also {
                    if (it) TouchRouter.tap(context, hit.x, hit.y, rect.width, rect.height)
                }
        }
    }

    fun scroll(distanceX: Float, distanceY: Float) {
        when (focused) {
            PhoneSplitPane.WEB -> web.scrollBy(distanceX, distanceY)
            PhoneSplitPane.PHONE_APP -> TouchRouter.scroll(context, distanceX, distanceY)
        }
    }

    fun fling(velocityX: Float, velocityY: Float) {
        when (focused) {
            PhoneSplitPane.WEB -> web.fling(velocityX, velocityY)
            PhoneSplitPane.PHONE_APP -> TouchRouter.scroll(context, velocityX / FLING_DIVISOR, velocityY / FLING_DIVISOR)
        }
    }

    fun scale(focusX: Float, focusY: Float, factor: Float) {
        val hit = hit(focusX, focusY) ?: return
        val rect = rects.getValue(hit.pane)
        when (hit.pane) {
            PhoneSplitPane.WEB -> web.scaleBy(factor, hit.x, hit.y)
            PhoneSplitPane.PHONE_APP -> TouchRouter.pinch(context, hit.x, hit.y, rect.width, rect.height, factor)
        }
    }

    fun focus(pane: PhoneSplitPane) {
        if (pane == focused || pane !in rects) return
        focused = pane
        paintOverlay()
    }

    /** Only captured values are read by the painter: it runs on the compositor's own thread. */
    private fun paintOverlay() {
        val phone = rects[PhoneSplitPane.PHONE_APP]
        val text = message
        val edge = if (rects.size > 1) rects[focused] else null
        val textPx = 16f * (dpi.takeIf { it > 0 } ?: 160) / 160f
        compositor?.setOverlay { canvas ->
            if (phone != null && text != null) drawMessage(canvas, phone, text, textPx)
            if (edge != null) drawEdge(canvas, edge)
        }
    }

    private fun drawMessage(canvas: Canvas, rect: DuoScreenLayout.Rect, text: String, textPx: Float) {
        // Opaque: after sharing stops, the pane still holds the last picture of the phone.
        canvas.drawRect(
            rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat(),
            Paint().apply { color = Color.rgb(0x16, 0x24, 0x1F) }
        )
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = textPx }
        val width = (rect.width - 2 * textPx).toInt().coerceAtLeast(1)
        val block = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        canvas.withTranslation(rect.left + textPx, rect.top + (rect.height - block.height) / 2f) { block.draw(this) }
    }

    private fun drawEdge(canvas: Canvas, rect: DuoScreenLayout.Rect) {
        val half = FOCUS_EDGE_PX / 2
        canvas.drawRect(
            rect.left + half, rect.top + half, rect.right - half, rect.bottom - half,
            Paint().apply {
                style = Paint.Style.STROKE
                strokeWidth = FOCUS_EDGE_PX
                color = dev.autobridge.ui.AutoBridgeDesign.ACCENT
            }
        )
    }
}
