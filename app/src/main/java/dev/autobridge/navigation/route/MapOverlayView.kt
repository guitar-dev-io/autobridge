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
import dev.autobridge.navigation.NavRect
import dev.autobridge.navigation.NavSettings
import dev.autobridge.navigation.NavVariant
import dev.autobridge.navigation.NavWidgetRenderer
import dev.autobridge.navigation.Navigation
import dev.autobridge.navigation.NavigationWidget

/**
 * What is drawn over the map: the same guidance card the other car screens use, a status line and
 * the map data attribution. It only paints; the template's buttons take the touches.
 */
@SuppressLint("ViewConstructor")
class MapOverlayView(context: Context) : View(context) {
    private val renderer = NavWidgetRenderer(context)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)

    /** The part of the view the car's own chrome leaves free. */
    var safeArea: NavRect? = null
        set(value) { field = value; invalidate() }

    /** A line about the session (routing, error, GPS), or null. */
    var status: String? = null
        set(value) { if (field != value) { field = value; invalidate() } }

    /** "Then: turn left", under the guidance card; null when there is no turn after the next. */
    var then: String? = null
        set(value) { if (field != value) { field = value; invalidate() } }

    /**
     * Where a started route goes and how long it is, while there is no GPS to guide by. Shown small
     * in place of the guidance card, which would be a large box with nothing to say.
     */
    var waiting: Pair<String, String>? = null
        set(value) { if (field != value) { field = value; invalidate() } }

    /** The signed limit in km/h, and what the battery or tank will hold on arrival; null where unknown. */
    var limit: Int? = null
        set(value) { if (field != value) { field = value; invalidate() } }
    var energy: String? = null
        set(value) { if (field != value) { field = value; invalidate() } }

    /** The guidance card on the right, for a driver who sits there. */
    var cardRight = false
        set(value) { if (field != value) { field = value; invalidate() } }

    /** Width of the guidance card for a view this wide; zero while there is no trip to show. */
    fun cardWidth(viewWidth: Int): Int =
        if (waiting != null) 0
        else if (Navigation.widgetsOn(NavSettings.current()) && Navigation.state.value.showsTrip) (viewWidth * cardShare(viewWidth)).toInt()
        else 0

    /** A narrow screen gives the card more of itself, an ultrawide one less, so the text stays readable. */
    private fun cardShare(viewWidth: Int): Float {
        val density = resources.displayMetrics.density
        return when {
            height > 0 && viewWidth > height * 2.2f -> 0.26f
            viewWidth / density < 900 -> 0.40f
            else -> CARD_SHARE
        }
    }

    override fun onDraw(canvas: Canvas) {
        val look = HomeDashboardLook.current()
        val palette = look.palette
        val density = resources.displayMetrics.density
        val area = safeArea ?: NavRect(0, 0, width, height)
        val card = cardWidth(width)
        val cardLeft = if (cardRight) area.right - card else area.left
        // What the card leaves of the map.
        val mapLeft = if (cardRight) area.left else area.left + card
        val mapRight = if (cardRight) area.right - card else area.right
        val following = then?.takeIf { card > 0 }
        val chip = if (following != null) (44 * density * look.textScale).toInt() else 0
        if (card > 0) {
            renderer.draw(canvas, NavRect(cardLeft, area.top, card, area.height - chip), Navigation.state.value,
                NavSettings.current(), NavigationWidget.theme(look), density, NavVariant.COCKPIT, NavigationWidget.speedKmh())
        }
        if (following != null) {
            fill.color = palette.background
            canvas.drawRect(cardLeft.toFloat(), (area.bottom - chip).toFloat(), (cardLeft + card).toFloat(), area.bottom.toFloat(), fill)
            fill.color = palette.cardFill
            val box = RectF(cardLeft + 6 * density, area.bottom - chip.toFloat(), cardLeft + card - 6 * density, area.bottom - 6 * density)
            canvas.drawRoundRect(box, 12 * density, 12 * density, fill)
            text.typeface = NavigationWidget.theme(look).regular
            text.textSize = 16f * density * look.textScale
            text.color = palette.textSecondary
            val shown = TextUtils.ellipsize(following, text, box.width() - 20 * density, TextUtils.TruncateAt.END).toString()
            canvas.drawText(shown, box.left + 10 * density, box.centerY() - (text.ascent() + text.descent()) / 2, text)
        }
        waiting?.let { (place, trip) -> drawWaiting(canvas, area, place, trip) }
        val pad = 6f * density
        drawTripChips(canvas, mapLeft + pad, area.bottom - 30f * density - if (status == null) 0f else 34f * density * look.textScale)
        text.typeface = NavigationWidget.theme(look).regular
        status?.let { line ->
            text.textSize = 16f * density * look.textScale
            val room = area.width - card - 4 * pad
            val shown = TextUtils.ellipsize(line, text, room, TextUtils.TruncateAt.END).toString()
            val w = text.measureText(shown)
            val left = mapLeft + (area.width - card - w) / 2f - pad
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
        canvas.drawRect(mapRight - w - 2 * pad, area.bottom - text.textSize - pad, mapRight.toFloat(), area.bottom.toFloat(), fill)
        text.color = palette.textSecondary
        canvas.drawText(MapStyle.ATTRIBUTION, mapRight - w - pad, area.bottom - pad / 2 - 1, text)
    }

    /** The speed limit sign, with the arrival forecast beside it, from [left] and up from [bottom]. */
    private fun drawTripChips(canvas: Canvas, left: Float, bottom: Float) {
        val look = HomeDashboardLook.current()
        val density = resources.displayMetrics.density * look.textScale
        var x = left
        limit?.let { kmh ->
            val radius = 28 * density
            val over = (NavigationWidget.speedKmh() ?: 0f) > kmh + OVER_KMH
            SpeedSign.draw(canvas, x + radius, bottom - radius, radius, kmh, over, look.palette, NavigationWidget.theme(look).bold)
            x += 2 * radius + 8 * density
        }
        energy?.let { line ->
            val pad = 8 * density
            text.typeface = NavigationWidget.theme(look).regular
            text.textSize = 16f * density
            val shown = TextUtils.ellipsize(line, text, width * 0.4f, TextUtils.TruncateAt.END).toString()
            fill.color = look.palette.cardFill
            canvas.drawRoundRect(RectF(x, bottom - text.textSize - 2 * pad, x + text.measureText(shown) + 2 * pad, bottom), 2 * pad, 2 * pad, fill)
            text.color = look.palette.text
            canvas.drawText(shown, x + pad, bottom - pad - text.descent() / 2, text)
        }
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
        val left = if (cardRight) area.right - 8f * density - wide else area.left + 8f * density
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
        const val CARD_SHARE = 0.34f
        /** Speedometers and GPS differ by a little; the sign turns red only beyond it. */
        const val OVER_KMH = 4
    }
}
