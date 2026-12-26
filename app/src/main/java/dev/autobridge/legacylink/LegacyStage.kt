package dev.autobridge.legacylink

import android.content.Context
import android.graphics.Color
import android.widget.FrameLayout
import dev.autobridge.logging.StructuredLog

/**
 * The whole legacy screen: a picture of the logical size, scaled into the display ([LegacyViewport],
 * the rest black), split into the home and, when asked, the second panel ([LegacyPaneLayout]).
 *
 * The views are scaled by the view system, so it also maps their touches; nothing is captured,
 * copied to a bitmap or encoded on the way to the display.
 */
internal class LegacyStage(context: Context, private val canOpenScreens: Boolean) : FrameLayout(context) {
    private var home: LegacyHomeView? = null
    private var panel: LegacyPanelView? = null
    private var started = false

    /** For diagnostics: the last layout put on screen. */
    var viewport: LegacyViewport? = null
        private set

    init {
        setBackgroundColor(Color.BLACK)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Children cannot be added during a layout pass.
        post(::rebuild)
    }

    fun rebuild() {
        if (width <= 0 || height <= 0) return
        release()
        removeAllViews()
        val config = LegacyLink.config
        val next = LegacyViewport.of(LegacySize(width, height), config.requestedSize, config.scaling)
        viewport = next
        val dpi = config.densityDpi.takeIf { it > 0 } ?: LegacyViewport.autoDensityDpi(next.logical)
        val density = dpi / 160f
        val (ox, oy) = LegacyViewport.overscanInsets(next.logical, config.overscanPercent)
        val area = PaneRect(ox, oy, next.logical.width - ox * 2, next.logical.height - oy * 2)
        val (main, side) = config.panes.split(area, (8 * density).toInt())

        val picture = FrameLayout(context)
        picture.pivotX = 0f
        picture.pivotY = 0f
        picture.scaleX = next.scaleX
        picture.scaleY = next.scaleY
        picture.translationX = next.left
        picture.translationY = next.top
        addView(picture, LayoutParams(next.logical.width, next.logical.height))

        // With one pane the home fills the picture and keeps the overscan margin as its safe area,
        // so the wallpaper still reaches the edges.
        val homeBox = if (side == null) PaneRect(0, 0, next.logical.width, next.logical.height) else main
        val safeX = if (side == null) ox else 0
        val safeY = if (side == null) oy else 0
        home = LegacyHomeView(context, density, safeX, safeY, canOpenScreens).also { picture.addView(it, boxParams(homeBox)) }
        panel = side?.let { box -> LegacyPanelView(context, config, density).also { picture.addView(it, boxParams(box)) } }
        StructuredLog.i("LEGACYLINK", "stage ${next.logical} on ${next.output} dpi=$dpi panes=${config.panes}")
        if (started) start()
    }

    private fun boxParams(box: PaneRect) = LayoutParams(box.width, box.height).apply {
        leftMargin = box.left
        topMargin = box.top
    }

    fun start() {
        started = true
        home?.start()
        panel?.start()
    }

    fun stop() {
        started = false
        home?.stop()
        panel?.stop()
    }

    fun release() {
        home?.release()
        panel?.release()
        home = null
        panel = null
    }
}
