package dev.autobridge.car

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import dev.autobridge.R
import dev.autobridge.navigation.NavRect
import dev.autobridge.navigation.NavSettings
import dev.autobridge.navigation.NavVariant
import dev.autobridge.navigation.NavWidgetRenderer
import dev.autobridge.navigation.Navigation
import dev.autobridge.navigation.NavigationWidget
import dev.autobridge.navigation.route.LocationFeed
import dev.autobridge.navigation.route.NativeNavigation
import dev.autobridge.navigation.route.NativeTexts
import dev.autobridge.navigation.route.RouteStatus
import dev.autobridge.navigation.route.SessionPhase
import kotlin.math.max
import kotlin.math.min

/**
 * The map side of the map home: the picture of our own map ([dev.autobridge.navigation.route.MapPanelFeed]),
 * the next turn over its top corner with the one after it, when we arrive and how far it is in the
 * bottom corner, and the speed. Everything shown is known; what is not is left out.
 */
internal class MapHomePane(private val context: Context) {
    private val turns = NavWidgetRenderer(context)
    private val texts = NativeTexts(context)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val image = Paint(Paint.FILTER_BITMAP_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val path = Path()
    private val source = Rect()
    private val target = RectF()

    fun draw(canvas: Canvas, layout: MapHomeLayout, look: HomeDashboardLook, density: Float, picture: Bitmap?, attribution: String) {
        val map = layout.map
        val whole = layout.picture
        val state = NativeNavigation.session.state.value
        val status = RouteStatus.line(context, texts, state, LocationFeed.fix.value)
        canvas.save()
        val round = look.palette.corners.card * density
        target.set(whole.left, whole.top, whole.right, whole.bottom)
        path.reset()
        path.addRoundRect(target, round, round, Path.Direction.CW)
        canvas.clipPath(path)
        if (picture != null) {
            drawPicture(canvas, whole, picture)
            drawAttribution(canvas, map, look, density, attribution)
        } else {
            fill.color = look.surface
            canvas.drawRect(whole.left, whole.top, whole.right, whole.bottom, fill)
            font(look, 18f * density * look.textScale, look.textSecondary)
            val shown = ellipsize(status ?: context.getString(R.string.car_map_home_loading), map.width * 0.8f)
            canvas.drawText(shown, map.centerX - text.measureText(shown) / 2f, map.centerY - (text.ascent() + text.descent()) / 2f, text)
        }

        val boxes = layout.overlay(density, look.textScale)
        val config = NavSettings.current()
        val navigation = Navigation.state.value
        val trip = Navigation.widgetsOn(config) && navigation.showsTrip
        var chipTop = boxes.turn.top
        if (trip) {
            drawTurn(canvas, boxes.turn, look, density)
            chipTop = boxes.chipTop
        }
        val then = state.progress?.takeIf { state.phase == SessionPhase.ACTIVE && !state.gpsLost && !it.offRoute }
            ?.then?.let { context.getString(R.string.route_then, texts.instruction(it)) }
        if (trip && then != null) chipTop = drawChip(canvas, boxes.turn.left, chipTop, boxes.chipWidth, then, look, density)
        if (picture != null && status != null) drawChip(canvas, boxes.turn.left, chipTop, boxes.chipWidth, status, look, density)

        val info = navigation.info
        if (trip && info != null) drawTrip(canvas, boxes.turn.left, boxes.bottom, boxes.tripWidth, turns.tripTexts(info, config), look, density)
        if (config.showSpeed) turns.speedTexts(NavigationWidget.speedKmh(), config)?.let { drawSpeed(canvas, map, boxes.bottom, it, look, density) }
        canvas.restore()
    }

    /** The picture across the map, from its top left corner: see [MapHomeLayout.pictureSize]. */
    private fun drawPicture(canvas: Canvas, map: MenuBox, picture: Bitmap) {
        // Only enlarged when it was drawn for a smaller map, until the next one arrives.
        val scale = max(1f, max(map.width / picture.width, map.height / picture.height))
        source.set(0, 0, min(picture.width, (map.width / scale).toInt()), min(picture.height, (map.height / scale).toInt()))
        target.set(map.left, map.top, map.right, map.bottom)
        canvas.drawBitmap(picture, source, target, image)
    }

    /** Required by the OpenStreetMap and OpenMapTiles licences. */
    private fun drawAttribution(canvas: Canvas, map: MenuBox, look: HomeDashboardLook, density: Float, line: String) {
        font(look, 10f * density, look.textSecondary)
        val shown = ellipsize(line, map.width * 0.9f)
        val pad = 4f * density
        // Clear of the card's round corner.
        val right = map.right - look.palette.corners.card * density * 0.6f
        val left = right - text.measureText(shown) - 2 * pad
        fill.color = HomeDashboardTheme.withAlpha(look.background, 0.7f)
        canvas.drawRect(left, map.bottom - text.textSize - 1.5f * pad, right, map.bottom, fill)
        canvas.drawText(shown, left + pad, map.bottom - pad, text)
    }

    private fun drawTurn(canvas: Canvas, box: MenuBox, look: HomeDashboardLook, density: Float) {
        // The renderer paints the page around its card; over a map only the card itself may show.
        val margin = CARD_MARGIN * density
        val radius = look.palette.corners.card * density
        target.set(box.left, box.top, box.right, box.bottom)
        canvas.save()
        path.reset()
        path.addRoundRect(target, radius, radius, Path.Direction.CW)
        canvas.clipPath(path)
        // Arrival and what is left have a card of their own here.
        turns.draw(
            canvas,
            NavRect(
                (box.left - margin).toInt(), (box.top - margin).toInt(),
                (box.width + 2 * margin).toInt() + 1, (box.height + 2 * margin).toInt() + 1
            ),
            Navigation.state.value, NavSettings.current().copy(showEta = false, showRemaining = false),
            NavigationWidget.theme(look), density, NavVariant.DUO
        )
        canvas.restore()
    }

    /** One line on a card as wide as it needs; returns where the next one may start. */
    private fun drawChip(canvas: Canvas, left: Float, top: Float, maxWidth: Float, line: String, look: HomeDashboardLook, density: Float): Float {
        val pad = 12f * density
        font(look, 16f * density * look.textScale, look.textPrimary)
        val shown = ellipsize(line, maxWidth - 2 * pad)
        val height = text.descent() - text.ascent() + pad
        card(canvas, left, top, left + text.measureText(shown) + 2 * pad, top + height, look, density)
        canvas.drawText(shown, left + pad, top + pad / 2f - text.ascent(), text)
        return top + height + pad / 2f
    }

    /** "ETA 23:12" over "13 h 24 min · 824 km". */
    private fun drawTrip(canvas: Canvas, left: Float, bottom: Float, maxWidth: Float, parts: List<String>, look: HomeDashboardLook, density: Float) {
        if (parts.isEmpty()) return
        val pad = 14f * density
        val room = maxWidth - 2 * pad
        val large = 24f * density * look.textScale
        val small = 18f * density * look.textScale
        font(look, large, look.textPrimary, bold = true)
        val first = ellipsize(parts.first(), room)
        val firstWidth = text.measureText(first)
        val firstHeight = text.descent() - text.ascent()
        val firstAscent = text.ascent()
        font(look, small, look.textSecondary)
        val rest = ellipsize(parts.drop(1).joinToString("  \u00b7  "), room)
        val restHeight = if (rest.isEmpty()) 0f else text.descent() - text.ascent()
        val top = bottom - firstHeight - restHeight - pad
        card(canvas, left, top, left + max(firstWidth, text.measureText(rest)) + 2 * pad, bottom, look, density)
        if (rest.isNotEmpty()) canvas.drawText(rest, left + pad, bottom - pad / 2f - text.descent(), text)
        font(look, large, look.textPrimary, bold = true)
        canvas.drawText(first, left + pad, top + pad / 2f - firstAscent, text)
    }

    private fun drawSpeed(canvas: Canvas, map: MenuBox, bottom: Float, speed: Pair<String, String>, look: HomeDashboardLook, density: Float) {
        // Clear of the attribution line under it.
        val base = bottom - 10f * density
        val size = 72f * density
        val right = map.right - (map.bottom - bottom)
        card(canvas, right - size, base - size, right, base, look, density, radius = size / 2f)
        val centre = right - size / 2f
        font(look, 28f * density, look.textPrimary, bold = true)
        text.textSize *= min(1f, size * 0.7f / text.measureText(speed.first))
        canvas.drawText(speed.first, centre - text.measureText(speed.first) / 2f, base - size * 0.42f, text)
        font(look, 12f * density, look.textSecondary)
        canvas.drawText(speed.second, centre - text.measureText(speed.second) / 2f, base - size * 0.2f, text)
    }

    /** Opaque whatever the card style: an outlined or glass card would let the map through its text. */
    private fun card(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, look: HomeDashboardLook, density: Float, radius: Float = 14f * density) {
        target.set(left, top, right, bottom)
        val round = min(radius, target.height() / 2f)
        fill.color = look.background
        canvas.drawRoundRect(target, round, round, fill)
        fill.color = look.card
        canvas.drawRoundRect(target, round, round, fill)
        if (look.hasCardEdge) {
            edge.color = look.cardEdge
            edge.strokeWidth = density
            canvas.drawRoundRect(target, round, round, edge)
        }
    }

    private fun font(look: HomeDashboardLook, size: Float, color: Int, bold: Boolean = false) {
        val theme = NavigationWidget.theme(look)
        text.typeface = if (bold) theme.bold else theme.regular
        text.textSize = size
        text.color = color
    }

    private fun ellipsize(value: String, width: Float): String =
        TextUtils.ellipsize(value, text, max(0f, width), TextUtils.TruncateAt.END).toString()

    private companion object {
        /** The margin [NavWidgetRenderer] keeps around its card, in dp. */
        const val CARD_MARGIN = 6f
    }
}
