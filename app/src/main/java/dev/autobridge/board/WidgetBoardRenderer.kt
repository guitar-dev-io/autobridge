package dev.autobridge.board

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.text.format.DateFormat
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import dev.autobridge.R
import dev.autobridge.car.CarTypefaces
import dev.autobridge.car.GaugeCarRenderer
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.library.HomeSection
import dev.autobridge.navigation.NavRect
import dev.autobridge.navigation.NavVariant
import dev.autobridge.navigation.NavWidgetRenderer
import dev.autobridge.navigation.NavigationWidget
import dev.autobridge.obd.CellKind
import dev.autobridge.obd.Gauge
import dev.autobridge.obd.GaugeCatalog
import dev.autobridge.obd.GaugeCell
import dev.autobridge.obd.GaugeLabels
import dev.autobridge.obd.GaugePage
import dev.autobridge.obd.GaugeStyle
import dev.autobridge.obd.PageLayout
import dev.autobridge.obd.ZoneColors
import java.util.Date
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Draws a [WidgetBoard] on a Canvas: the car surface, and the same picture as the phone editor's
 * preview. Colours, fonts, corners and text size come from [HomeDashboardLook], gauges from
 * [GaugeCarRenderer] and guidance from [NavWidgetRenderer], so a widget looks as its own screen
 * does.
 */
internal class WidgetBoardRenderer(private val context: Context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val path = Path()
    private val faces = CarTypefaces()
    private val gauges = GaugeCarRenderer { gauge -> GaugeLabels.text(context, gauge) }
    private val navigation = NavWidgetRenderer(context)

    class Frame(
        val board: WidgetBoard,
        val data: BoardData,
        val look: HomeDashboardLook,
        val style: GaugeStyle,
        val density: Float,
        /** Shown in the middle of a board with no widgets on it. */
        val emptyText: String = ""
    )

    fun draw(canvas: Canvas, full: BoardRect, frame: Frame) {
        canvas.drawColor(frame.look.background)
        faces.update(frame.look.font, frame.look.thai)
        val (banner, area) = BoardAlerts.split(full, frame.density, frame.data.alerts.isNotEmpty())
        if (banner != null) drawAlerts(canvas, banner, frame)
        if (frame.board.widgets.isEmpty()) {
            message(canvas, area, frame.emptyText, frame.look.textSecondary, 20f * frame.density)
            return
        }
        for (widget in frame.board.widgets) {
            val cell = WidgetBoard.rect(area, widget)
            canvas.save()
            canvas.clipRect(cell.left, cell.top, cell.right, cell.bottom)
            drawWidget(canvas, widget, cell, frame)
            canvas.restore()
        }
    }

    /** The most urgent warning across the top, with a count of the others. */
    private fun drawAlerts(canvas: Canvas, banner: BoardRect, frame: Frame) {
        val look = frame.look
        val d = frame.density
        val box = card(banner, d)
        fill.color = look.hue(ZoneColors.DANGER)
        val radius = look.cardRadius.coerceAtMost(box.height / d / 2) * d
        canvas.drawRoundRect(rectF(box), radius, radius, fill)
        val alerts = frame.data.alerts
        val more = if (alerts.size > 1) "  +${alerts.size - 1}" else ""
        val size = min(20f * d * look.textScale.coerceIn(0.9f, 1.3f), box.height * 0.6f)
        val inner = BoardRect(box.left + 12f * d, box.top, box.right - 12f * d, box.bottom)
        message(canvas, inner, "! ${alerts.first().text}$more", look.background, size)
    }

    /** The visible card inside a widget's cells. */
    fun card(cell: BoardRect, density: Float): BoardRect {
        val m = MARGIN_DP * density
        return BoardRect(cell.left + m, cell.top + m, cell.right - m, cell.bottom - m)
    }

    private fun drawWidget(canvas: Canvas, widget: BoardWidget, cell: BoardRect, frame: Frame) {
        val data = frame.data
        val card = card(cell, frame.density)
        when (widget.type) {
            WidgetType.NAVIGATION -> drawNavigation(canvas, cell, card, frame)
            WidgetType.GAUGE -> drawGauge(canvas, Gauge(widget.param), card, frame)
            WidgetType.NOW_PLAYING -> drawNowPlaying(canvas, card, frame)
            WidgetType.SHORTCUT -> drawShortcut(canvas, widget.param, card, frame)
            WidgetType.CLOCK -> {
                val now = Date()
                val locale = context.resources.configuration.locales[0]
                val date = DateFormat.format(DateFormat.getBestDateTimePattern(locale, "EEE d MMM"), now).toString()
                fact(canvas, card, frame, "", BoardFact(DateFormat.getTimeFormat(context).format(now), date), big = true)
            }
            WidgetType.SPEED -> {
                val kmh = data.speedKmh
                val shown = kmh?.let { (if (data.imperial) it * MILES_PER_KM else it).roundToInt().toString() } ?: "—"
                val unit = context.getString(if (data.imperial) dev.autobridge.common.R.string.nav_unit_mph else dev.autobridge.common.R.string.nav_unit_kmh)
                fact(canvas, card, frame, "", BoardFact(shown, unit), big = true)
            }
            WidgetType.WEATHER -> fact(canvas, card, frame, title(widget), data.weather ?: empty(R.string.board_weather_empty))
            WidgetType.TRIP -> fact(canvas, card, frame, title(widget), data.trip ?: empty(R.string.board_trip_empty))
            WidgetType.PARKING -> fact(canvas, card, frame, title(widget), data.parking ?: empty(R.string.my_car_parking_empty))
            WidgetType.FUEL -> fact(canvas, card, frame, title(widget), data.fuel ?: empty(R.string.board_fuel_empty))
            WidgetType.MAINTENANCE ->
                fact(canvas, card, frame, title(widget), data.maintenance ?: empty(R.string.my_car_maint_empty))
            WidgetType.SYSTEM -> {
                val s = data.system
                val value = s?.let { reading ->
                    listOfNotNull(reading.cpuPercent?.let { "CPU $it%" }, "RAM ${reading.ramPercent}%").joinToString("  ")
                } ?: "—"
                val temp = s?.tempC?.let { "${it.roundToInt()}°C" }.orEmpty()
                fact(canvas, card, frame, title(widget), BoardFact(value, temp))
            }
        }
    }

    private fun empty(res: Int) = BoardFact("—", context.getString(res))

    /** The widget's name, as the editor lists it and an information card is headed. */
    fun title(widget: BoardWidget): String = when (widget.type) {
        WidgetType.GAUGE -> GaugeLabels.text(context, Gauge(widget.param))
        WidgetType.SHORTCUT -> section(widget.param)?.title(context) ?: widget.param
        else -> title(context, widget.type)
    }

    private fun drawCard(canvas: Canvas, card: BoardRect, frame: Frame, outline: Int? = null) {
        val look = frame.look
        val radius = look.cardRadius * frame.density
        val box = rectF(card)
        fill.color = look.card
        canvas.drawRoundRect(box, radius, radius, fill)
        if (look.hasCardEdge || outline != null) {
            stroke.color = outline ?: look.cardEdge
            stroke.strokeWidth = (if (outline != null) 2.5f else 1f) * frame.density
            canvas.drawRoundRect(box, radius, radius, stroke)
        }
    }

    /** A heading, a value as large as the card allows, and a line under it. */
    private fun fact(canvas: Canvas, card: BoardRect, frame: Frame, heading: String, fact: BoardFact, big: Boolean = false) {
        val look = frame.look
        drawCard(canvas, card, frame, if (fact.alert) look.accent else null)
        val d = frame.density
        val scale = look.textScale.coerceIn(0.9f, 1.3f)
        val pad = min(12f * d, card.height * 0.1f)
        val inner = BoardRect(card.left + pad, card.top + pad, card.right - pad, card.bottom - pad)
        // A short card has room for two lines: the name and the line under the value share one.
        val short = heading.isNotEmpty() && inner.height < SHORT_CARD_DP * d
        @Suppress("NAME_SHADOWING")
        val heading = if (short && fact.detail.isNotEmpty()) "$heading · ${fact.detail}" else heading
        val detail = if (short) "" else fact.detail
        val small = min(16f * d * scale, inner.height * if (short) 0.32f else 0.24f)
        val headingHeight = if (heading.isEmpty()) 0f else small * 1.3f
        val detailHeight = if (detail.isEmpty()) 0f else small * 1.3f
        val room = inner.height - headingHeight - detailHeight
        val valueSize = min(if (big) room * 0.85f else 30f * d * scale, room * 0.85f)
        var y = inner.top + (inner.height - headingHeight - detailHeight - valueSize * 1.2f).coerceAtLeast(0f) / 2f
        if (heading.isNotEmpty()) {
            line(canvas, heading, inner, y, small, look.textSecondary, false)
            y += headingHeight
        }
        // A figure cut short reads as a different figure, so this one shrinks as far as it needs to.
        line(canvas, fact.value, inner, y, valueSize, look.textPrimary, true, minShrink = MIN_VALUE_SHRINK)
        y += valueSize * 1.2f
        if (detail.isNotEmpty()) line(canvas, detail, inner, y, small, look.textSecondary, false)
    }

    /** One centred line at [top]: shrunk a little to fit, then cut with an ellipsis. */
    private fun line(
        canvas: Canvas, value: String, box: BoardRect, top: Float, size: Float, color: Int, bold: Boolean,
        minShrink: Float = MIN_SHRINK
    ) {
        text.typeface = if (bold) faces.bold else faces.regular
        text.textSize = size
        text.color = color
        val wide = text.measureText(value)
        // Glyph widths do not scale exactly with the size: aim a little inside, or the last letters are cut.
        if (wide > box.width && wide > 0f) text.textSize = size * (box.width * FIT_MARGIN / wide).coerceAtLeast(minShrink)
        val shown = TextUtils.ellipsize(value, text, box.width.coerceAtLeast(0f), TextUtils.TruncateAt.END).toString()
        val metrics = text.fontMetrics
        val baseline = top + size * 0.6f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(shown, (box.left + box.right) / 2f - text.measureText(shown) / 2f, baseline, text)
    }

    private fun message(canvas: Canvas, box: BoardRect, value: String, color: Int, size: Float) =
        line(canvas, value, box, (box.top + box.bottom) / 2f - size * 0.6f, size, color, false)

    private fun drawNowPlaying(canvas: Canvas, card: BoardRect, frame: Frame) {
        val look = frame.look
        val d = frame.density
        val playing = frame.data.nowPlaying
        if (playing == null) {
            fact(canvas, card, frame, title(context, WidgetType.NOW_PLAYING), BoardFact("—", context.getString(R.string.board_nothing_playing)))
            return
        }
        drawCard(canvas, card, frame)
        val buttons = NowPlayingButtons.rects(card, d)
        val pad = 10f * d
        val textBox = BoardRect(card.left + pad, card.top + pad, card.right - pad, buttons.getValue(NowPlayingButtons.Button.PLAY).top - pad / 2)
        val scale = look.textScale.coerceIn(0.9f, 1.3f)
        val titleSize = min(26f * d * scale, textBox.height * 0.45f)
        val subSize = min(18f * d * scale, textBox.height * 0.3f)
        val sub = playing.subtitle.takeIf { textBox.height >= (titleSize + subSize) * 1.25f }.orEmpty()
        val used = titleSize * 1.25f + if (sub.isEmpty()) 0f else subSize * 1.25f
        val top = textBox.top + (textBox.height - used).coerceAtLeast(0f) / 2f
        line(canvas, playing.title, textBox, top, titleSize, look.textPrimary, true)
        if (sub.isNotEmpty()) line(canvas, sub, textBox, top + titleSize * 1.25f, subSize, look.textSecondary, false)

        for ((button, box) in buttons) {
            val primary = button == NowPlayingButtons.Button.PLAY
            val enabled = primary ||
                (button == NowPlayingButtons.Button.PREVIOUS && playing.hasPrevious) ||
                (button == NowPlayingButtons.Button.NEXT && playing.hasNext)
            fill.color = if (primary) look.accent else look.control
            canvas.drawOval(rectF(box), fill)
            val color = when {
                primary -> look.onAccent
                enabled -> look.textPrimary
                else -> look.controlDisabledGlyph
            }
            val glyph = when (button) {
                NowPlayingButtons.Button.PREVIOUS -> R.drawable.ic_radio_prev
                NowPlayingButtons.Button.NEXT -> R.drawable.ic_radio_next
                NowPlayingButtons.Button.PLAY -> if (playing.playing) R.drawable.ic_radio_pause else R.drawable.ic_radio_play
            }
            val size = box.width * 0.55f
            icon(canvas, glyph, (box.left + box.right - size) / 2f, (box.top + box.bottom - size) / 2f, size, color)
        }
    }

    private fun drawShortcut(canvas: Canvas, param: String, card: BoardRect, frame: Frame) {
        val look = frame.look
        val d = frame.density
        drawCard(canvas, card, frame)
        val section = section(param) ?: return
        val color = look.chip(section.accent)
        val label = section.title(context)
        // Beside the icon when the card is long, under it when tall, and the icon alone when neither.
        val textSize = min(20f * d * look.textScale.coerceIn(0.9f, 1.3f), card.height * 0.3f)
        val beside = card.width >= card.height * 2.2f
        val under = !beside && card.height >= 76f * d
        val size = min(card.height * if (under) 0.45f else 0.6f, min(card.width * 0.7f, 56f * d))
        val iconLeft = if (beside) card.left + 10f * d else (card.left + card.right - size) / 2f
        val iconTop = if (under) card.top + (card.height - size - textSize * 1.4f) / 2f else (card.top + card.bottom - size) / 2f
        fill.color = color.fill
        val radius = look.chipRadius(size / d) * d
        canvas.drawRoundRect(RectF(iconLeft, iconTop, iconLeft + size, iconTop + size), radius, radius, fill)
        icon(canvas, section.iconRes, iconLeft + size * 0.2f, iconTop + size * 0.2f, size * 0.6f, color.glyph)
        if (beside) {
            val box = BoardRect(iconLeft + size + 6f * d, card.top, card.right - 6f * d, card.bottom)
            line(canvas, label, box, (card.top + card.bottom) / 2f - textSize * 0.6f, textSize, look.textPrimary, false)
        } else if (under) {
            val box = BoardRect(card.left + 4f * d, card.top, card.right - 4f * d, card.bottom)
            line(canvas, label, box, iconTop + size + textSize * 0.2f, textSize, look.textPrimary, false)
        }
    }

    private fun drawNavigation(canvas: Canvas, cell: BoardRect, card: BoardRect, frame: Frame) {
        if (!frame.data.navConfig.enabled) {
            fact(canvas, card, frame, title(context, WidgetType.NAVIGATION), empty(R.string.board_navigation_off))
            return
        }
        // It draws its own card, inset by the same margin as the others.
        navigation.draw(
            canvas,
            NavRect(cell.left.roundToInt(), cell.top.roundToInt(), cell.width.roundToInt(), cell.height.roundToInt()),
            frame.data.nav, frame.data.navConfig, NavigationWidget.theme(frame.look), frame.density,
            NavVariant.DUO, frame.data.speedKmh
        )
    }

    private fun drawGauge(canvas: Canvas, gauge: Gauge, card: BoardRect, frame: Frame) {
        // Saved for a car profile that had it; the one in use now may not.
        if (GaugeCatalog.info(gauge) == null) {
            fact(canvas, card, frame, gauge.id, empty(R.string.board_gauge_unavailable))
            return
        }
        val ratio = card.width / card.height.coerceAtLeast(1f)
        val kind = if (ratio in 0.75f..1.35f) CellKind.DIAL else CellKind.TILE
        val data = frame.data
        gauges.drawCell(
            canvas, GaugeCell(gauge, kind, card.left, card.top, card.right, card.bottom),
            GaugeCarRenderer.Frame(
                telemetry = data.telemetry,
                nowMs = data.nowElapsedMs,
                imperial = data.imperial,
                page = GaugePage(PageLayout.DIAL1, listOf(gauge)),
                pageIndex = 0,
                pageCount = 1,
                pageTitle = "",
                status = "",
                notice = null,
                alert = null,
                density = frame.density,
                style = frame.style,
                look = frame.look
            )
        )
    }

    private fun icon(canvas: Canvas, @DrawableRes res: Int, left: Float, top: Float, size: Float, color: Int) {
        val drawable = ContextCompat.getDrawable(context, res)?.mutate() ?: return
        drawable.setTint(color)
        drawable.setBounds(left.roundToInt(), top.roundToInt(), (left + size).roundToInt(), (top + size).roundToInt())
        drawable.draw(canvas)
    }

    private fun rectF(r: BoardRect) = RectF(r.left, r.top, r.right, r.bottom)

    companion object {
        /** The gap around each card; the navigation widget insets its own card by the same. */
        const val MARGIN_DP = 6f
        private const val MIN_SHRINK = 0.7f
        private const val MIN_VALUE_SHRINK = 0.35f
        private const val FIT_MARGIN = 0.96f
        private const val SHORT_CARD_DP = 72f
        private const val MILES_PER_KM = 0.621371f

        fun section(param: String): HomeSection? = HomeSection.entries.firstOrNull { it.name == param }

        fun title(context: Context, type: WidgetType): String = context.getString(
            when (type) {
                WidgetType.CLOCK -> R.string.board_widget_clock
                WidgetType.NOW_PLAYING -> R.string.board_widget_now_playing
                WidgetType.NAVIGATION -> R.string.board_widget_navigation
                WidgetType.SPEED -> R.string.board_widget_speed
                WidgetType.GAUGE -> R.string.board_widget_gauge
                WidgetType.WEATHER -> R.string.board_widget_weather
                WidgetType.TRIP -> R.string.board_widget_trip
                WidgetType.PARKING -> R.string.board_widget_parking
                WidgetType.FUEL -> R.string.board_widget_fuel
                WidgetType.MAINTENANCE -> R.string.board_widget_maintenance
                WidgetType.SYSTEM -> R.string.board_widget_system
                WidgetType.SHORTCUT -> R.string.board_widget_shortcut
            }
        )
    }
}
