package dev.autobridge.duoscreen

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import dev.autobridge.design.CarLook
import dev.autobridge.design.ThemeHolder
import dev.autobridge.navigation.NavConfig
import dev.autobridge.navigation.NavMap
import dev.autobridge.navigation.NavPosition
import dev.autobridge.navigation.NavRect
import dev.autobridge.navigation.NavSettings
import dev.autobridge.navigation.NavSize
import dev.autobridge.navigation.NavSlot
import dev.autobridge.navigation.NavSpeed
import dev.autobridge.navigation.NavVariant
import dev.autobridge.navigation.NavWidgetRenderer
import dev.autobridge.navigation.NavWidgetTheme
import dev.autobridge.navigation.Navigation
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The navigation widget beside the panes. It is drawn by AutoBridge itself, not launched as an app
 * in a pane, so it costs no display and needs no more than the session already has.
 *
 * Its place is kept for as long as it is switched on, whether or not a trip is running: panes that
 * resized each time navigation started or stopped would relaunch their apps' layouts.
 */
internal class DuoScreenNavPanel(private val context: Context) {
    private companion object {
        const val CARD_SHARE = 0.4f
        const val CREDIT_DP = 9f
    }

    private val renderer = NavWidgetRenderer(context)
    private var scope = MainScope()
    private var speed: NavSpeed.Feed? = null
    private var map: NavMap.Feed? = null
    private var watching = false

    /** The part of [area] left for the panes, and the panel's own rectangle (null when off). */
    fun split(area: Rect): Pair<Rect, NavRect?> {
        val config = NavSettings.current()
        val split = NavSlot.split(
            NavRect(area.left, area.top, area.width(), area.height()),
            if (Navigation.widgetsOn(config)) config.duoScreen else NavPosition.OFF,
            // A panel over every pane would leave nothing of Duo Screen.
            config.duoSize.takeIf { it != NavSize.FULL } ?: NavSize.HALF
        )
        // With no panel the map is told so, and lets go of the GPS.
        if (split.widget == null) map?.picture(0, 0)
        val rest = split.rest
        return Rect(rest.left, rest.top, rest.right, rest.bottom) to split.widget
    }

    /** Calls [onLayout] when the panel's place changes, [onContent] when only what it shows does. */
    fun start(onLayout: () -> Unit, onContent: () -> Unit) {
        if (watching) return
        watching = true
        painted = onContent
        scope = MainScope()
        var placed = placement(NavSettings.current())
        val native = Navigation.state.map { Navigation.nativeActive }.distinctUntilChanged()
        scope.launch {
            combine(NavSettings.config, native) { config, _ -> config }.collect { config ->
                syncSpeed(config)
                val next = placement(config)
                if (next != placed) {
                    placed = next
                    onLayout()
                } else onContent()
            }
        }
        scope.launch { Navigation.state.drop(1).collect { onContent() } }
        map = NavMap.open?.let { open -> runCatching { open(context) }.getOrNull() }
            ?.also { feed -> scope.launch { feed.changes.collect { onContent() } } }
    }

    fun stop() {
        if (!watching) return
        watching = false
        scope.cancel()
        painted = null
        speed?.close()
        speed = null
        map?.close()
        map = null
    }

    private fun placement(config: NavConfig) = Triple(Navigation.widgetsOn(config), config.duoScreen, config.duoSize)

    private fun syncSpeed(config: NavConfig) {
        val wanted = Navigation.widgetsOn(config) && config.duoScreen != NavPosition.OFF && config.showSpeed
        if (wanted && speed == null) {
            speed = NavSpeed.open?.let { open -> runCatching { open(context) }.getOrNull() }
                ?.also { feed -> scope.launch { feed.changes.collect { painted?.invoke() } } }
        } else if (!wanted && speed != null) {
            speed?.close()
            speed = null
        }
    }

    private var painted: (() -> Unit)? = null

    /** A painter for [panel] as things stand now; runs on the compositor's thread. */
    fun painter(panel: NavRect, density: Float): (Canvas) -> Unit {
        val state = Navigation.state.value
        val config = NavSettings.current()
        val look = CarLook.current()
        val kmh = speed?.kmh()
        val theme = NavWidgetTheme(
            palette = look.palette,
            iconStyle = ThemeHolder.spec.iconStyle,
            textScale = look.textScale,
            regular = Typeface.DEFAULT,
            bold = Typeface.DEFAULT_BOLD
        )
        val variant = if (config.showSpeed && kmh != null) NavVariant.COCKPIT else NavVariant.DUO
        // Asking for no size while the panel has no place for it keeps the map unused.
        val feed = map.takeIf { Navigation.widgetsOn(config) }
        // Only the part the card leaves, so that the vehicle is in the middle of what shows.
        val (card, open) = NavSlot.withMap(NavRect(0, 0, panel.width, panel.height), CARD_SHARE)
        val picture = feed?.picture(open.width, open.height)
        val credit = feed?.attribution.orEmpty()
        return { canvas ->
            if (picture == null) {
                renderer.draw(canvas, NavRect(0, 0, panel.width, panel.height), state, config, theme, density, variant, kmh)
            } else {
                // The card, the map under or beside it, and the data credit at the map's foot.
                canvas.drawBitmap(picture, null, Rect(open.left, open.top, open.right, open.bottom), Paint(Paint.FILTER_BITMAP_FLAG))
                renderer.draw(canvas, card, state, config, theme, density, variant, kmh)
                val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = look.palette.text
                    textSize = CREDIT_DP * density
                    setShadowLayer(2 * density, 0f, 0f, look.palette.background)
                }
                val fit = open.width / (text.measureText(credit) + 8 * density)
                if (fit < 1f) text.textSize *= fit
                canvas.drawText(credit, open.left + 4 * density, open.bottom - 4 * density, text)
            }
        }
    }
}
