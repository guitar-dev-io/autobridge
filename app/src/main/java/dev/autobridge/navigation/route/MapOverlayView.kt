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

    /** Width of the guidance card for a view this wide; zero while there is no trip to show. */
    fun cardWidth(viewWidth: Int): Int =
        if (Navigation.widgetsOn(NavSettings.current()) && Navigation.state.value.showsTrip) (viewWidth * CARD_SHARE).toInt()
        else 0

    override fun onDraw(canvas: Canvas) {
        val look = HomeDashboardLook.current()
        val palette = look.palette
        val density = resources.displayMetrics.density
        val area = safeArea ?: NavRect(0, 0, width, height)
        val card = cardWidth(width)
        if (card > 0) {
            renderer.draw(canvas, NavRect(area.left, area.top, card, area.height), Navigation.state.value,
                NavSettings.current(), NavigationWidget.theme(look), density, NavVariant.COCKPIT, NavigationWidget.speedKmh())
        }
        val pad = 6f * density
        text.typeface = NavigationWidget.theme(look).regular
        status?.let { line ->
            text.textSize = 16f * density * look.textScale
            val room = area.width - card - 4 * pad
            val shown = TextUtils.ellipsize(line, text, room, TextUtils.TruncateAt.END).toString()
            val w = text.measureText(shown)
            val left = area.left + card + (area.width - card - w) / 2f - pad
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

    private companion object {
        const val CARD_SHARE = 0.34f
    }
}
