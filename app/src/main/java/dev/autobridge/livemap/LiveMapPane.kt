package dev.autobridge.livemap

import android.content.Context
import android.os.PowerManager
import android.view.Surface
import dev.autobridge.display.PerformanceMode
import dev.autobridge.display.PerformancePolicy
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Rect
import dev.autobridge.duoscreen.render.DuoScreenCompositor

/**
 * The live map as one pane of a [DuoScreenCompositor], which both the car home and Multi-app draw
 * with. The captured window goes from Android straight into the pane's texture: no bitmap, no copy
 * through the CPU.
 */
class LiveMapPane(
    context: Context,
    private val compositor: DuoScreenCompositor,
    private val paneId: Int,
    private val target: Surface,
    private var rect: Rect,
    override val dpi: Int
) : LiveMapSession.Output {
    private val power = context.applicationContext.getSystemService(PowerManager::class.java)
    private val onLevel: (PerformancePolicy.Level) -> Unit = { pace() }
    private var shown = true

    override val priority = LiveMapSession.PRIORITY_CAR
    override val boxWidth: Int get() = rect.width
    override val boxHeight: Int get() = rect.height

    fun open() {
        PerformanceMode.addListener(onLevel)
        pace()
        compositor.setPictureListener(paneId) { LiveMapSession.pictureArrived() }
        LiveMapSession.attach(this)
    }

    fun close() {
        LiveMapSession.detach(this)
        PerformanceMode.removeListener(onLevel)
    }

    fun resize(next: Rect) {
        if (next == rect) return
        val sameSize = next.width == rect.width && next.height == rect.height
        rect = next
        if (!sameSize) LiveMapSession.update(this)
    }

    /** Off the screen (the car took the surface back): nothing is copied until it returns. */
    fun setVisible(visible: Boolean) {
        if (visible == shown) return
        shown = visible
        if (visible) LiveMapSession.attach(this) else LiveMapSession.detach(this)
    }

    override fun surface(width: Int, height: Int): Surface? {
        compositor.setContentSize(paneId, width, height)
        return target.takeIf { it.isValid }
    }

    // A picture from an earlier capture, or from before another screen took over, is not this one.
    override fun onShown(shown: Boolean) {
        if (!shown) compositor.clearFrame(paneId)
    }

    private fun pace() = compositor.setFrameInterval(
        paneId, LiveMapPacing.intervalMs(PerformanceMode.level.mirrorFpsCap, power?.isPowerSaveMode == true)
    )
}

/** How often the map is redrawn. A map does not need the panel's full rate, and heat costs more. */
object LiveMapPacing {
    const val FPS = 30
    const val POWER_SAVE_FPS = 15

    /** Frames arrive on the display's beat, so the wait is a little short of the period to catch it. */
    private const val SLACK_MS = 4L

    fun fps(levelCap: Int?, powerSave: Boolean): Int =
        listOfNotNull(FPS, levelCap, POWER_SAVE_FPS.takeIf { powerSave }).min()

    fun intervalMs(levelCap: Int?, powerSave: Boolean): Long = 1_000L / fps(levelCap, powerSave) - SLACK_MS
}
