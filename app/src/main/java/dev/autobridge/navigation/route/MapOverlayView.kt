package dev.autobridge.navigation.route

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.car.MapHomeLayout
import dev.autobridge.car.MapHomePane
import dev.autobridge.car.MenuBox
import dev.autobridge.navigation.NavRect
import dev.autobridge.navigation.NavSettings
import dev.autobridge.navigation.Navigation
import dev.autobridge.navigation.NavigationWidget

/**
 * What is drawn over the map: the same small cards the map home uses, a status line and
 * the map data attribution. It only paints; the template's buttons take the touches.
 */
@SuppressLint("ViewConstructor")
class MapOverlayView(context: Context) : View(context) {
    private val cards = MapHomePane(context)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)

    /** The part of the view the car's own chrome leaves free. */
    var safeArea: NavRect? = null
        set(value) { field = value; invalidate() }

    /** A line about the session (routing, error, GPS), or null. */
    var status: String? = null
        set(value) { if (field != value) { field = value; invalidate() } }

    /**
     * Where a started route goes and how long it is, while there is no GPS to guide by. Shown small
     * in place of the guidance card, which would be a large box with nothing to say.
     */
    var waiting: Pair<String, String>? = null
        set(value) { if (field != value) { field = value; invalidate() } }

    /** What the battery or tank will hold on arrival; null where unknown. */
    var energy: String? = null
        set(value) { if (field != value) { field = value; invalidate() } }

    /** The cards on the right, for a driver who sits there. */
    var cardRight = false
        set(value) { if (field != value) { field = value; invalidate() } }

    /**
     * How far the vehicle is kept from the cards' side, so that they do not lie on the road ahead; zero with
     * no trip, and on an upright screen, where the cards are above and below the vehicle instead.
     */
    fun aside(viewWidth: Int): Int =
        if (!upright && waiting == null && Navigation.widgetsOn(NavSettings.current()) && Navigation.state.value.showsTrip) (viewWidth * ASIDE).toInt()
        else 0

    /** Taller than wide: the car's buttons are in the lower corners then, and the top is free across. */
    val upright get() = height > width

    /** The cards' density: the map home's a little larger, less so on a small area. */
    private fun cardDensity(area: NavRect): Float {
        val density = resources.displayMetrics.density
        return density * CARD_SCALE * MapHomeLayout.fit(area.width / density, area.height / density)
    }

    /**
     * Where the top of the camera's room goes: under the turn banner where it would lie on the road ahead,
     * as in a narrow pane, and otherwise at the top of the free area. The same near the turn and far from it,
     * so that the map does not move when the banner grows.
     */
    fun cameraTop(viewWidth: Int): Int {
        val area = safeArea ?: NavRect(0, 0, width, height)
        if (waiting != null || !Navigation.widgetsOn(NavSettings.current()) || !Navigation.state.value.showsTrip) return area.top
        val density = cardDensity(area)
        val textScale = HomeDashboardLook.current().textScale
        val box = MenuBox(area.left.toFloat(), area.top.toFloat(), area.right.toFloat(), area.bottom.toFloat())
        val over = MapHomeLayout.over(box, density, textScale, true, viewWidth.toFloat(), upright, cardRight)
        val vehicleX = if (upright) viewWidth / 2f else (area.left + aside(viewWidth) + viewWidth) / 2f
        return MapHomeLayout.clearBelow(over, density, textScale, vehicleX)?.toInt() ?: area.top
    }

    override fun onDraw(canvas: Canvas) {
        val look = HomeDashboardLook.current()
        val palette = look.palette
        val density = resources.displayMetrics.density
        val area = safeArea ?: NavRect(0, 0, width, height)
        if (waiting == null) {
            cards.drawOver(canvas, MenuBox(area.left.toFloat(), area.top.toFloat(), area.right.toFloat(), area.bottom.toFloat()),
                look, cardDensity(area), listOfNotNull(status, energy), cardRight,
                width.toFloat().takeIf { upright })
        }
        waiting?.let { (place, trip) -> drawWaiting(canvas, area, place, trip) }
        val pad = 6f * density
        text.typeface = NavigationWidget.theme(look).regular
        // With no cards the line has the bottom to itself.
        status?.takeIf { waiting != null }?.let { line ->
            text.textSize = 16f * density * look.textScale
            val room = area.width - 4 * pad
            val shown = TextUtils.ellipsize(line, text, room, TextUtils.TruncateAt.END).toString()
            val w = text.measureText(shown)
            val left = area.left + (area.width - w) / 2f - pad
            val bottom = area.bottom - 30f * density
            fill.color = palette.cardFill
            canvas.drawRoundRect(RectF(left, bottom - text.textSize - 2 * pad, left + w + 2 * pad, bottom), pad * 2, pad * 2, fill)
            text.color = palette.text
            canvas.drawText(shown, left + pad, bottom - pad - text.descent() / 2, text)
        }
        // Required by the OpenStreetMap and OpenMapTiles licences.
        text.textSize = 10f * density
        val w = text.measureText(MapStyle.ATTRIBUTION)
        fill.color = palette.background
        canvas.drawRect(area.right - w - 2 * pad, area.bottom - text.textSize - pad, area.right.toFloat(), area.bottom.toFloat(), fill)
        text.color = palette.textSecondary
        canvas.drawText(MapStyle.ATTRIBUTION, area.right - w - pad, area.bottom - pad / 2 - 1, text)
    }

    private fun drawWaiting(canvas: Canvas, area: NavRect, place: String, trip: String) {
        val look = HomeDashboardLook.current()
        val theme = NavigationWidget.theme(look)
        val density = resources.displayMetrics.density
        val scale = density * look.textScale
        val pad = 14f * density
        val room = area.width * 0.4f
        text.typeface = theme.regular
        text.textSize = 18f * scale
        val name = TextUtils.ellipsize(place, text, room, TextUtils.TruncateAt.END).toString()
        val nameWidth = text.measureText(name)
        text.textSize = 24f * scale
        val figures = TextUtils.ellipsize(trip, text, room, TextUtils.TruncateAt.END).toString()
        val wide = maxOf(nameWidth, text.measureText(figures)) + 2 * pad
        val left = if (upright) (width - wide) / 2f else if (cardRight) area.right - 8f * density - wide else area.left + 8f * density
        val top = area.top + 8f * density
        val box = RectF(left, top, left + wide, top + 58f * scale + 2 * pad)
        fill.color = look.palette.cardFill
        canvas.drawRoundRect(box, 16 * density, 16 * density, fill)
        text.color = look.palette.text
        canvas.drawText(figures, box.left + pad, box.top + pad + 22f * scale, text)
        text.textSize = 18f * scale
        text.color = look.palette.textSecondary
        canvas.drawText(name, box.left + pad, box.bottom - pad - 5f * scale, text)
    }

    private companion object {
        const val ASIDE = 0.2f
        /** Read from further away than the map home's, which has less room. */
        const val CARD_SCALE = 1.15f
    }
}
