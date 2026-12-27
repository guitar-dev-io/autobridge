package dev.autobridge.livemap

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import dev.autobridge.R
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.car.HomeDashboardTheme
import dev.autobridge.car.MenuBox
import dev.autobridge.ui.AppFonts

/** What each state says, in one place for the car, Multi-app and the phone page. */
internal object LiveMapText {
    fun title(status: LiveMapStatus): Int = when (status.state) {
        LiveMapState.UNSUPPORTED -> R.string.live_map_unsupported
        LiveMapState.DISCONNECTED -> R.string.live_map_disconnected
        LiveMapState.CONNECTING -> R.string.live_map_connecting
        LiveMapState.CAPTURING -> R.string.live_map_capturing
        LiveMapState.PAUSED -> R.string.live_map_paused
        LiveMapState.ERROR -> R.string.live_map_error
    }

    fun body(status: LiveMapStatus): Int = when (status.state) {
        LiveMapState.UNSUPPORTED -> R.string.live_map_unsupported_text
        LiveMapState.DISCONNECTED -> R.string.live_map_disconnected_text
        LiveMapState.CONNECTING -> R.string.live_map_connecting_text
        LiveMapState.CAPTURING -> R.string.live_map_capturing_text
        LiveMapState.PAUSED -> R.string.live_map_paused_text
        LiveMapState.ERROR -> when (status.error) {
            LiveMapError.WRONG_CONTENT -> R.string.live_map_error_wrong_content
            LiveMapError.CAPTURE_LOST -> R.string.live_map_error_lost
            LiveMapError.DISPLAY_FAILED -> R.string.live_map_error_display
            LiveMapError.START_FAILED, null -> R.string.live_map_error_start
        }
    }
}

/**
 * Paints what lies over the live map: its controls while it runs, and the state with its Start
 * button while it does not. Colours, corners and font come from the car look, so it follows every
 * theme with nothing of its own to set. Main thread only.
 */
internal class LiveMapCard(private val context: Context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val title = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val body = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val icons = HashMap<Int, Drawable?>()
    private var buttons: List<LiveMapButton> = emptyList()

    fun hit(x: Float, y: Float): LiveMapAction? = buttons.firstOrNull { it.box.contains(x, y) }?.action

    /** Whether the map's own picture is to be seen in [status]; otherwise the card covers it. */
    fun showsPicture(status: LiveMapStatus) =
        status.state == LiveMapState.CAPTURING || status.state == LiveMapState.PAUSED

    fun draw(canvas: Canvas, map: MenuBox, status: LiveMapStatus, size: LiveMapFeature.Size?, density: Float, look: HomeDashboardLook) {
        val picture = showsPicture(status)
        val corner = if (picture) LiveMapWidgetLayout.buttons(map, status.state, size, density)
        else LiveMapWidgetLayout.buttons(map, status.state, size, density).filter { it.action != LiveMapAction.OPEN_MAPS }
        canvas.save()
        canvas.clipRect(map.left, map.top, map.right, map.bottom)
        if (!picture) {
            fill.color = look.surface
            canvas.drawRoundRect(map.left, map.top, map.right, map.bottom, look.cardRadius * density, look.cardRadius * density, fill)
        } else if (status.state == LiveMapState.PAUSED) {
            fill.color = HomeDashboardTheme.withAlpha(look.background, PAUSED_SCRIM)
            canvas.drawRect(map.left, map.top, map.right, map.bottom, fill)
        }
        var start: LiveMapButton? = null
        if (status.state != LiveMapState.CAPTURING) start = drawMessage(canvas, map, status, density, look)
        else if (status.still) drawStill(canvas, map, density, look)
        corner.forEach { drawRound(canvas, it, density, look) }
        canvas.restore()
        buttons = corner + listOfNotNull(start)
    }

    /** A band along the top of the picture; see [LiveMapStatus.still]. */
    private fun drawStill(canvas: Canvas, map: MenuBox, density: Float, look: HomeDashboardLook) {
        val pad = 8f * density
        val width = (map.width - 2 * pad).toInt()
        if (width <= 0) return
        body.typeface = Typeface.create(AppFonts.forChoice(look.font, look.thai), 400, false)
        body.textSize = look.text(14f) * density
        body.color = look.textPrimary
        val label = centred(context.getString(R.string.live_map_still), body, width, 2)
        fill.color = HomeDashboardTheme.withAlpha(look.background, STILL_SCRIM)
        canvas.drawRect(map.left, map.top, map.right, map.top + label.height + 2 * pad, fill)
        canvas.save()
        canvas.translate(map.left + pad, map.top + pad)
        label.draw(canvas)
        canvas.restore()
    }

    private fun drawMessage(canvas: Canvas, map: MenuBox, status: LiveMapStatus, density: Float, look: HomeDashboardLook): LiveMapButton? {
        val pad = 16f * density
        val width = (map.width - 2 * pad).toInt()
        val strip = (LiveMapWidgetLayout.BUTTON_DP + 16f) * density
        val room = map.height - strip
        if (width <= 0 || room <= 0) return null
        val face = AppFonts.forChoice(look.font, look.thai)
        title.typeface = Typeface.create(face, 700, false)
        body.typeface = Typeface.create(face, 400, false)
        title.textSize = look.text(20f) * density
        body.textSize = look.text(15f) * density
        title.color = look.textPrimary
        body.color = look.textSecondary
        val head = centred(context.getString(LiveMapText.title(status)), title, width, 3)
        val canStart = status.state == LiveMapState.DISCONNECTED || status.state == LiveMapState.ERROR
        val gap = 8f * density
        val startRoom = if (canStart) LiveMapWidgetLayout.BUTTON_DP * density + 2 * gap else 0f
        val lines = ((room - head.height - gap - startRoom) / (body.fontSpacing * LINE)).toInt().coerceIn(0, 8)
        val text = if (lines > 0) centred(context.getString(LiveMapText.body(status)), body, width, lines) else null
        val height = head.height + (text?.let { gap + it.height } ?: 0f) + startRoom
        var y = (map.top + (room - height) / 2f).coerceAtLeast(map.top + gap)
        canvas.save()
        canvas.translate(map.left + pad, y)
        head.draw(canvas)
        if (text != null) {
            canvas.translate(0f, head.height + gap)
            text.draw(canvas)
        }
        canvas.restore()
        if (!canStart) return null
        y += head.height + (text?.let { gap + it.height } ?: 0f) + 2 * gap
        val button = LiveMapWidgetLayout.startButton(map, y, density)
        fill.color = look.accent
        val radius = look.buttonRadius * density
        canvas.drawRoundRect(button.box.left, button.box.top, button.box.right, button.box.bottom, radius, radius, fill)
        title.color = look.onAccent
        title.textSize = look.text(17f) * density
        val label = centred(context.getString(R.string.live_map_start_on_phone), title, button.box.width.toInt(), 1)
        canvas.save()
        canvas.translate(button.box.left, button.box.centerY - label.height / 2f)
        label.draw(canvas)
        canvas.restore()
        return button
    }

    private fun drawRound(canvas: Canvas, button: LiveMapButton, density: Float, look: HomeDashboardLook) {
        val box = button.box
        fill.color = HomeDashboardTheme.withAlpha(look.control, CONTROL_ALPHA)
        canvas.drawOval(RectF(box.left, box.top, box.right, box.bottom), fill)
        val icon = icon(iconOf(button.action)) ?: return
        val half = 13f * density
        icon.setTint(look.textPrimary)
        icon.setBounds(
            (box.centerX - half).toInt(), (box.centerY - half).toInt(),
            (box.centerX + half).toInt(), (box.centerY + half).toInt()
        )
        icon.draw(canvas)
    }

    private fun icon(@DrawableRes id: Int): Drawable? = icons.getOrPut(id) { ContextCompat.getDrawable(context, id)?.mutate() }

    @DrawableRes
    private fun iconOf(action: LiveMapAction): Int = when (action) {
        LiveMapAction.START -> R.drawable.ic_browser_play
        LiveMapAction.STOP -> R.drawable.ic_browser_close
        LiveMapAction.OPEN_MAPS -> R.drawable.ic_menu_phone
        LiveMapAction.EXPAND -> R.drawable.ic_menu_expand
        LiveMapAction.COMPACT -> R.drawable.ic_menu_collapse
        LiveMapAction.FULLSCREEN -> R.drawable.ic_browser_fullscreen
        LiveMapAction.EXIT_FULLSCREEN -> R.drawable.ic_browser_fullscreen_exit
    }

    private fun centred(value: String, paint: TextPaint, width: Int, lines: Int): StaticLayout =
        StaticLayout.Builder.obtain(value, 0, value.length, TextPaint(paint), width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(lines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setLineSpacing(0f, LINE)
            .build()

    private companion object {
        const val PAUSED_SCRIM = 0.78f
        const val STILL_SCRIM = 0.8f
        const val CONTROL_ALPHA = 0.88f
        const val LINE = 1.15f
    }
}
