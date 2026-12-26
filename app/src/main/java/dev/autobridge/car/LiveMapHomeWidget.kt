package dev.autobridge.car

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Picture
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.view.Surface
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Rect
import dev.autobridge.duoscreen.render.DuoScreenCompositor
import dev.autobridge.livemap.LiveMapAction
import dev.autobridge.livemap.LiveMapCard
import dev.autobridge.livemap.LiveMapFeature
import dev.autobridge.livemap.LiveMapPane
import dev.autobridge.livemap.LiveMapSession
import dev.autobridge.livemap.LiveMapWidgetLayout
import dev.autobridge.logging.StructuredLog

/**
 * The live map on the car home. The home is still painted by [HomeDashboardRenderer] with its
 * usual layout, only into the part of the screen the map leaves; the map is a pane of the
 * compositor Multi-app uses, under a hole in that painting.
 *
 * Only made while [LiveMapFeature] is on. A home without it never touches any of this.
 */
internal class LiveMapHomeWidget(private val context: Context) {
    private companion object {
        const val PANE = 0
        const val TAG = "LiveMap"
    }

    private val compositor = DuoScreenCompositor()
    private val card = LiveMapCard(context)
    private val hole = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
    private var pane: LiveMapPane? = null
    private var width = 0
    private var height = 0

    var size = LiveMapFeature.size(context)
        private set
    private var split: LiveMapWidgetLayout.Split? = null

    /** Takes [surface] over; false when it cannot be drawn into, and the caller paints it as before. */
    fun attach(surface: Surface, width: Int, height: Int, dpi: Int, safe: MenuBox, density: Float): Boolean {
        this.width = width
        this.height = height
        if (!compositor.attachBlocking(surface, width, height)) {
            StructuredLog.w(TAG, "no compositor on the car surface")
            return false
        }
        val map = place(safe, density).map.toRect()
        val target = compositor.addPaneBlocking(PANE, map) ?: run {
            compositor.stopBlocking()
            return false
        }
        pane = LiveMapPane(context, compositor, PANE, target, map, dpi).also { it.open() }
        return true
    }

    /** Lets go of the surface and of the capture's picture; the capture itself carries on. */
    fun release() {
        pane?.close()
        pane = null
        compositor.stopBlocking()
    }

    /** Lays the map out in [safe]; [LiveMapWidgetLayout.Split.home] is what is left for the home. */
    fun place(safe: MenuBox, density: Float): LiveMapWidgetLayout.Split {
        val next = LiveMapWidgetLayout.split(safe, size, density)
        if (next != split) {
            split = next
            val rect = next.map.toRect()
            compositor.setRect(PANE, rect)
            pane?.resize(rect)
        }
        return next
    }

    /** Null when the tap is not on the map; [Tap.action] is null on the picture itself. */
    fun tap(x: Float, y: Float): Tap? {
        val map = split?.map ?: return null
        return if (map.contains(x, y)) Tap(card.hit(x, y)) else null
    }

    data class Tap(val action: LiveMapAction?)

    /** Handles a size control; false for any other. */
    fun resize(action: LiveMapAction): Boolean {
        size = when (action) {
            LiveMapAction.EXPAND -> LiveMapFeature.Size.EXPANDED
            LiveMapAction.COMPACT -> LiveMapFeature.Size.COMPACT
            LiveMapAction.FULLSCREEN -> LiveMapFeature.Size.FULLSCREEN
            LiveMapAction.EXIT_FULLSCREEN -> LiveMapFeature.size(context)
            else -> return false
        }
        LiveMapFeature.setSize(context, size)
        return true
    }

    /**
     * Repaints the home and the map's controls. Recorded here and played back on the compositor's
     * thread, because the home's renderer belongs to this one.
     */
    fun draw(density: Float, look: HomeDashboardLook, paintHome: (Canvas) -> Unit) {
        val split = split ?: return
        val status = LiveMapSession.status.value
        val picture = Picture()
        val canvas = picture.beginRecording(width, height)
        if (split.home != null) paintHome(canvas) else canvas.drawColor(look.background)
        val map = split.map
        val radius = if (split.home == null) 0f else look.cardRadius * density
        canvas.drawRoundRect(map.left, map.top, map.right, map.bottom, radius, radius, hole)
        card.draw(canvas, map, status, size, density, look)
        picture.endRecording()
        compositor.setOverlay { it.drawPicture(picture) }
    }

    fun frameStats() = compositor.frameStats(PANE)

    private fun MenuBox.toRect() = Rect(left.toInt(), top.toInt(), width.toInt(), height.toInt())
}
