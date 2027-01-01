package dev.autobridge.navigation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Typeface
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import dev.autobridge.common.R
import dev.autobridge.design.IconStyle
import dev.autobridge.design.ThemePalette
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** What the host surface is drawn with; every colour and radius comes from the app's theme. */
data class NavWidgetTheme(
    val palette: ThemePalette,
    val iconStyle: IconStyle = IconStyle.TINTED,
    val textScale: Float = 1f,
    val regular: Typeface = Typeface.DEFAULT,
    val bold: Typeface = Typeface.DEFAULT_BOLD
)

/** DUO is the guidance card; COCKPIT adds the speed and keeps only what reads at a glance. */
enum class NavVariant { DUO, COCKPIT }

/**
 * Draws the navigation widget on a Canvas, into any rectangle: a tall side column, a square-ish
 * half, or a shallow band. Text that does not fit is shrunk, then cut with an ellipsis; a line
 * there is no height for is left out, least important first.
 */
class NavWidgetRenderer(private val context: Context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val path = Path()

    /** A row that [wraps] is written over more lines rather than cut; [continued] are the lines after its first. */
    private class Row(val value: String, val size: Float, val color: Int, val bold: Boolean,
        val wraps: Boolean = false, val continued: Boolean = false)

    fun draw(
        canvas: Canvas,
        bounds: NavRect,
        state: NavState,
        config: NavConfig,
        theme: NavWidgetTheme,
        density: Float,
        variant: NavVariant,
        speedKmh: Float? = null
    ) {
        if (bounds.width <= 0 || bounds.height <= 0) return
        val p = theme.palette
        val margin = 6f * density
        val card = RectF(bounds.left + margin, bounds.top + margin, bounds.right - margin, bounds.bottom - margin)
        val radius = p.corners.card * density
        // The page colour first: an outlined or glass card has no opaque fill of its own.
        fill.color = p.background
        canvas.drawRect(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(), fill)
        fill.color = p.cardFill
        canvas.drawRoundRect(card, radius, radius, fill)
        if (p.cardEdge != p.cardFill) {
            line.color = p.cardEdge
            line.strokeWidth = density
            canvas.drawRoundRect(card, radius, radius, line)
        }

        canvas.save()
        canvas.clipRect(card)
        val pad = min(14f * density, card.height() * 0.08f)
        val inner = RectF(card.left + pad, card.top + pad, card.right - pad, card.bottom - pad)

        val speed = if (variant == NavVariant.COCKPIT && config.showSpeed) NavFormat.speed(speedKmh, config.unit, labels()) else null
        val info = state.info
        val shape = shapeOf(inner)
        if (speed != null) {
            val box = if (shape == Shape.TALL) RectF(inner.left, inner.top, inner.right, inner.top + inner.height() * 0.28f)
            else RectF(inner.left, inner.top, inner.left + inner.width() * if (shape == Shape.BAND) 0.2f else 0.3f, inner.bottom)
            drawSpeed(canvas, box, speed, theme, density, limitText(speedKmh, state, config))
            line.color = p.hairline
            line.strokeWidth = density
            if (shape == Shape.TALL) {
                canvas.drawLine(inner.left, box.bottom + pad / 2, inner.right, box.bottom + pad / 2, line)
                inner.top = box.bottom + pad
            } else {
                canvas.drawLine(box.right + pad / 2, inner.top, box.right + pad / 2, inner.bottom, line)
                inner.left = box.right + pad
            }
        }

        if (info != null && state.status == NavStatus.ACTIVE) {
            drawGuidance(canvas, inner, info, config, theme, density)
        } else {
            drawMessage(canvas, inner, state, theme, density)
        }
        canvas.restore()
    }

    private enum class Shape { TALL, BOX, BAND }

    private fun shapeOf(box: RectF) = when {
        box.height() > box.width() * 1.05f -> Shape.TALL
        box.width() > box.height() * 2.6f -> Shape.BAND
        else -> Shape.BOX
    }

    private fun drawGuidance(
        canvas: Canvas, box: RectF, info: NavInfo, config: NavConfig, theme: NavWidgetTheme, d: Float
    ) {
        val p = theme.palette
        val s = theme.textScale.coerceIn(0.9f, 1.3f)
        val locale: Locale = context.resources.configuration.locales[0]
        val next = info.nextDistance?.let { NavFormat.distance(it, config.unit, labels(), locale) }
        val road = info.roadName ?: info.instruction.takeIf { info.exitLabel == null }
        val exit = info.roundaboutExit?.let { context.getString(R.string.nav_roundabout_exit, it) } ?: info.exitLabel
        val trip = tripTexts(info, config)
        val gap = 10f * d
        if (info.lanes.isNotEmpty() && box.height() >= LANES_FROM * d) {
            // Along the bottom, in every shape: the rest is laid out in what is above.
            val strip = min(46f * d, box.height() * 0.24f)
            drawLanes(canvas, RectF(box.left, box.bottom - strip, box.right, box.bottom), info.lanes, theme, d, centered = true)
            drawGuidance(canvas, RectF(box.left, box.top, box.right, box.bottom - strip - gap), info.copy(lanes = emptyList()), config, theme, d)
            return
        }
        when (shapeOf(box)) {
            Shape.TALL -> {
                val top = box.top + provider(canvas, box, info, theme, d)
                // Duration and distance share a line, so both survive on a short car screen.
                val eta = trip.take(if (config.showEta && info.etaText != null) 1 else 0)
                val remaining = trip.drop(eta.size).joinToString("  ·  ")
                // The arrow gives up height to a wrapped name, then the big text does, before a row is dropped.
                val least = box.height() * 0.18f
                val rows = fitted(box.bottom - top - gap - least, box.width(), theme) { scale ->
                    listOfNotNull(
                        next?.let { Row(it, min(box.width() * 0.24f, 52f * d) * s * scale, p.text, true) },
                        road?.let { Row(it, 22f * d * s * scale, p.text, false, wraps = true) },
                        exit?.let { Row(it, 18f * d * s, p.accent, true) },
                    ) + (eta + listOfNotNull(remaining.ifEmpty { null })).map { Row(it, 17f * d * s, p.textSecondary, false) }
                }
                val arrow = fitArrow(min(box.width() * 0.72f, box.height() * 0.34f), box.bottom - top - gap - heightOf(rows), least)
                // Arrow and text are centred as one block, so a tall column has no hole in it.
                val text = min(heightOf(rows), box.bottom - top - arrow - gap)
                val start = top + max(0f, box.bottom - top - arrow - gap - text) / 2f
                drawArrow(canvas, RectF(box.centerX() - arrow / 2, start, box.centerX() + arrow / 2, start + arrow), info, theme)
                rows(canvas, RectF(box.left, start + arrow + gap, box.right, start + arrow + gap + text), rows, theme, centered = true)
            }
            Shape.BOX -> {
                val top = box.top + provider(canvas, box, info, theme, d)
                // The arrow gives up height to a wrapped name, then the name shrinks, before a row is dropped.
                val least = (box.bottom - top) * 0.35f
                val foot = fitted(box.bottom - top - gap - least, box.width(), theme) { scale ->
                    listOfNotNull(
                        road?.let { Row(it, 22f * d * s * scale, p.text, false, wraps = true) },
                        trip.takeIf { it.isNotEmpty() }?.let { Row(it.joinToString("  ·  "), 17f * d * s, p.textSecondary, false) },
                    )
                }
                val arrow = fitArrow(min((box.bottom - top) * 0.55f, box.width() * 0.4f), box.bottom - top - gap - heightOf(foot), least)
                // The distance leaves the exit its line beside a smaller arrow.
                val beside = if (exit == null) arrow else arrow / LINE - 18f * d * s
                val head = listOfNotNull(
                    next?.let { Row(it, minOf(arrow * 0.45f, 56f * d, beside / s) * s, p.text, true) },
                    exit?.let { Row(it, 18f * d * s, p.accent, true) },
                )
                val below = min(heightOf(foot), box.bottom - top - arrow - gap)
                val start = top + max(0f, box.bottom - top - arrow - gap - below) / 2f
                drawArrow(canvas, RectF(box.left, start, box.left + arrow, start + arrow), info, theme)
                rows(canvas, RectF(box.left + arrow + gap, start, box.right, start + arrow), head, theme)
                rows(canvas, RectF(box.left, start + arrow + gap, box.right, start + arrow + gap + below), foot, theme)
            }
            Shape.BAND -> {
                val arrow = min(box.height(), box.width() * 0.2f)
                drawArrow(canvas, RectF(box.left, box.centerY() - arrow / 2, box.left + arrow, box.centerY() + arrow / 2), info, theme)
                val side = if (trip.isEmpty()) 0f else box.width() * 0.3f
                rows(
                    canvas, RectF(box.left + arrow + gap, box.top, box.right - side, box.bottom),
                    listOfNotNull(
                        next?.let { Row(it, min(box.height() * 0.46f, 44f * d) * s, p.text, true) },
                        listOfNotNull(exit, road).joinToString("  ·  ").takeIf { it.isNotEmpty() }?.let { Row(it, min(box.height() * 0.24f, 22f * d) * s, p.text, false, wraps = true) },
                    ), theme
                )
                if (trip.isNotEmpty()) {
                    rows(
                        canvas, RectF(box.right - side + gap, box.top, box.right, box.bottom),
                        trip.map { Row(it, min(box.height() * 0.22f, 18f * d) * s, p.textSecondary, false) }, theme
                    )
                }
            }
        }
    }

    /** The "navigating, per Google Maps" line; returns the height it took (none when cramped). */
    private fun provider(canvas: Canvas, box: RectF, info: NavInfo, theme: NavWidgetTheme, d: Float): Float {
        val size = 13f * d
        if (box.height() < 130f * d) return 0f
        fill.color = theme.palette.good
        canvas.drawCircle(box.left + size * 0.35f, box.top + size * 0.6f, size * 0.32f, fill)
        prepare(theme, size, theme.palette.textSecondary, bold = false)
        val shown = ellipsize(info.provider.label, box.width() - size)
        canvas.drawText(shown, box.left + size, box.top + size, text)
        return size * 1.6f
    }

    private fun drawMessage(canvas: Canvas, box: RectF, state: NavState, theme: NavWidgetTheme, d: Float) {
        val p = theme.palette
        val s = theme.textScale.coerceIn(0.9f, 1.3f)
        val message = context.getString(
            when (state.status) {
                NavStatus.NO_NAVIGATION -> R.string.nav_status_none
                NavStatus.WAITING -> R.string.nav_status_waiting
                NavStatus.ACTIVE -> R.string.nav_status_waiting
                NavStatus.REROUTING -> R.string.nav_status_rerouting
                NavStatus.ARRIVED -> R.string.nav_status_arrived
                NavStatus.ENDED -> R.string.nav_status_ended
                NavStatus.PERMISSION_REQUIRED -> R.string.nav_status_permission
                NavStatus.PROVIDER_UNAVAILABLE -> R.string.nav_status_unavailable
                NavStatus.STALE -> R.string.nav_status_stale
                NavStatus.NO_GPS -> R.string.nav_status_no_gps
            }
        )
        val color = when (state.status) {
            NavStatus.STALE, NavStatus.PERMISSION_REQUIRED, NavStatus.PROVIDER_UNAVAILABLE -> p.warn
            NavStatus.ARRIVED -> p.good
            NavStatus.REROUTING -> p.accent
            else -> p.textSecondary
        }
        val size = min(20f * d * s, max(12f * d, box.height() * 0.22f))
        // Wrapped on spaces; Thai has few, so an over-long piece is cut with an ellipsis.
        prepare(theme, size, color, bold = false)
        val lines = mutableListOf<String>()
        for (word in message.split(' ')) {
            val joined = if (lines.isEmpty()) word else lines.last() + " " + word
            if (lines.isNotEmpty() && text.measureText(joined) <= box.width()) lines[lines.lastIndex] = joined else lines.add(word)
        }
        rows(canvas, box, lines.map { Row(it, size, color, false) }, theme, centered = true)
    }

    /** The posted limit and whether [speedKmh] is over it, or null while it is not known. */
    private fun limitText(speedKmh: Float?, state: NavState, config: NavConfig): Pair<String, Boolean>? {
        val limit = state.info?.speedLimitKmh?.takeIf { state.status == NavStatus.ACTIVE } ?: return null
        return (speedTexts(limit.toFloat(), config)?.first ?: return null) to isOver(speedKmh, limit)
    }

    /** GPS speed wavers by a few km/h; that alone is not speeding. */
    fun isOver(speedKmh: Float?, limitKmh: Int?): Boolean =
        speedKmh != null && limitKmh != null && speedKmh > limitKmh + OVER_KMH

    /** The road sign: red ring, white face, black figures, whatever the theme. */
    fun drawLimit(canvas: Canvas, x: Float, y: Float, radius: Float, value: String, theme: NavWidgetTheme) {
        fill.color = 0xFFFFFFFF.toInt()
        canvas.drawCircle(x, y, radius, fill)
        line.color = 0xFFD9202E.toInt()
        line.strokeWidth = radius * 0.2f
        canvas.drawCircle(x, y, radius * 0.88f, line)
        prepare(theme, radius * 0.95f, 0xFF111111.toInt(), bold = true)
        text.textSize *= min(1f, radius * 1.35f / text.measureText(value))
        canvas.drawText(value, x - text.measureText(value) / 2f, y - (text.ascent() + text.descent()) / 2f, text)
    }

    /** One cell per lane, left to right, the ones to take filled in. */
    fun drawLanes(canvas: Canvas, box: RectF, lanes: List<NavLane>, theme: NavWidgetTheme, d: Float, centered: Boolean = false) {
        if (lanes.isEmpty() || box.width() <= 0f || box.height() <= 0f) return
        val p = theme.palette
        val gap = 4f * d
        val cell = min(box.height() * 1.25f, (box.width() - gap * (lanes.size - 1)) / lanes.size)
        val used = cell * lanes.size + gap * (lanes.size - 1)
        var x = if (centered) box.centerX() - used / 2f else box.left
        val round = min(8f * d, cell * 0.2f)
        for (lane in lanes) {
            val take = lane.recommended != null
            fill.color = if (take) p.accent else p.raised
            canvas.drawRoundRect(RectF(x, box.top, x + cell, box.bottom), round, round, fill)
            // A lane to take shows the arrow to follow; another one, up to two of its own.
            val arrows = lane.recommended?.let(::listOf) ?: lane.directions.take(2).ifEmpty { listOf(Maneuver.STRAIGHT) }
            val size = min(box.height() * 0.74f, cell * 0.86f / arrows.size)
            var left = x + (cell - size * arrows.size) / 2f
            for (arrow in arrows) {
                ManeuverArrow.draw(canvas, RectF(left, box.centerY() - size / 2f, left + size, box.centerY() + size / 2f), arrow,
                    if (take) p.onAccent else p.textSecondary, line, fill, path)
                left += size
            }
            x += cell + gap
        }
    }

    private fun drawSpeed(
        canvas: Canvas, whole: RectF, speed: Pair<String, String>, theme: NavWidgetTheme, d: Float,
        limit: Pair<String, Boolean>?
    ) {
        val box = RectF(whole)
        if (limit != null) {
            val radius = min(34f * d, if (box.width() > box.height()) min(box.height() * 0.4f, box.width() * 0.2f) else min(box.width() * 0.36f, box.height() * 0.18f))
            if (box.width() > box.height()) {
                drawLimit(canvas, box.right - radius, box.centerY(), radius, limit.first, theme)
                box.right -= 2 * radius + 6f * d
            } else {
                drawLimit(canvas, box.centerX(), box.bottom - radius, radius, limit.first, theme)
                box.bottom -= 2 * radius + 6f * d
            }
        }
        val size = min(box.height() * 0.6f, box.width() * 0.5f)
        rows(
            canvas, box,
            listOf(Row(speed.first, size, if (limit?.second == true) theme.palette.danger else theme.palette.text, true), Row(speed.second, max(12f * d, size * 0.24f), theme.palette.textSecondary, false)),
            theme, centered = true
        )
    }

    /** Stacks [rows] in [box], vertically centred, dropping from the end what has no room. */
    private fun rows(canvas: Canvas, box: RectF, rows: List<Row>, theme: NavWidgetTheme, centered: Boolean = false) {
        if (rows.isEmpty() || box.width() <= 0f || box.height() <= 0f) return
        val shown = wrapped(rows, box.width(), theme).toMutableList()
        fun height() = heightOf(shown)
        // Half a pixel of slack: a box sized from these rows must not lose one to rounding.
        while (shown.size > 1 && !shown.last().continued && height() > box.height() + 0.5f) shown.removeAt(shown.lastIndex)
        val shrink = min(1f, box.height() / height())
        var y = box.top + (box.height() - height() * shrink) / 2f
        for (row in shown) {
            var size = row.size * shrink
            prepare(theme, size, row.color, row.bold)
            val wide = text.measureText(row.value)
            if (wide > box.width()) {
                size *= max(MIN_SHRINK, box.width() / wide)
                text.textSize = size
            }
            val value = ellipsize(row.value, box.width())
            val x = if (centered) box.centerX() - text.measureText(value) / 2f else box.left
            val cell = row.size * shrink * LINE
            val metrics = text.fontMetrics
            canvas.drawText(value, x, y + cell / 2f - (metrics.ascent + metrics.descent) / 2f, text)
            y += cell
        }
    }

    /** [arrow], or as much of it as [room] leaves, but not under [least]. */
    private fun fitArrow(arrow: Float, room: Float, least: Float) = max(min(arrow, room), min(arrow, least))

    /** The largest of [build]'s sizes whose wrapped rows are no taller than [room], else the smallest. */
    private fun fitted(room: Float, width: Float, theme: NavWidgetTheme, build: (Float) -> List<Row>): List<Row> {
        var rows = emptyList<Row>()
        for (scale in SCALES) {
            rows = wrapped(build(scale), width, theme)
            if (heightOf(rows) <= room) break
        }
        return rows
    }

    private fun wrapped(rows: List<Row>, width: Float, theme: NavWidgetTheme) =
        rows.flatMap { if (it.wraps) wrapped(it, width, theme) else listOf(it) }

    /**
     * [row] on as many lines as keep it whole at no less than the smallest size it may be shrunk to,
     * all of one size.
     */
    private fun wrapped(row: Row, width: Float, theme: NavWidgetTheme): List<Row> {
        prepare(theme, row.size, row.color, row.bold)
        if (text.measureText(row.value) * MIN_SHRINK <= width) return listOf(row)
        text.textSize = row.size * MIN_SHRINK
        // A little inside the width: text does not scale exactly with its size, and a line must not be cut.
        val room = width * 0.96f
        val layout = StaticLayout.Builder.obtain(row.value, 0, row.value.length, TextPaint(text), room.toInt()).build()
        val lines = (0 until layout.lineCount).map { row.value.substring(layout.getLineStart(it), layout.getLineEnd(it)).trim() }
        val widest = lines.maxOf { text.measureText(it) }
        val size = row.size * min(1f, MIN_SHRINK * room / widest)
        return lines.mapIndexed { i, line -> Row(line, size, row.color, row.bold, continued = i > 0) }
    }

    private fun heightOf(rows: List<Row>) = rows.sumOf { (it.size * LINE).toDouble() }.toFloat()

    private fun prepare(theme: NavWidgetTheme, size: Float, color: Int, bold: Boolean) {
        text.typeface = if (bold) theme.bold else theme.regular
        text.textSize = size
        text.color = color
    }

    private fun ellipsize(value: String, width: Float): String =
        TextUtils.ellipsize(value, text, max(0f, width), TextUtils.TruncateAt.END).toString()

    /**
     * The maneuver chip: the provider's own picture when there is one (it is what Maps itself
     * shows), else an arrow drawn for the maneuver read from the text, else a neutral dot.
     */
    /** The manoeuvre arrow on its chip, for screens that lay out the words themselves. */
    fun drawArrow(canvas: Canvas, box: RectF, info: NavInfo, theme: NavWidgetTheme) {
        val p = theme.palette
        val (chip, ink) = when (theme.iconStyle) {
            IconStyle.ACCENT -> p.accent to p.onAccent
            IconStyle.MONO -> p.raised to p.text
            else -> (p.iconFill ?: p.accentSoft) to p.accent
        }
        fill.color = chip
        val radius = p.corners.tile / 100f * box.width()
        canvas.drawRoundRect(box, radius, radius, fill)
        val inset = box.width() * 0.12f
        val glyph = RectF(box.left + inset, box.top + inset, box.right - inset, box.bottom - inset)
        val picture = info.icon?.payload as? Bitmap
        if (picture != null && !picture.isRecycled) {
            bitmapPaint.colorFilter = PorterDuffColorFilter(ink, PorterDuff.Mode.SRC_IN)
            canvas.drawBitmap(picture, null, glyph, bitmapPaint)
            return
        }
        ManeuverArrow.draw(canvas, glyph, info.maneuver, ink, line, fill, path)
    }

    /** Arrival, time left and distance left, each only when known and switched on. */
    fun tripTexts(info: NavInfo, config: NavConfig): List<String> = buildList {
        if (config.showEta) info.etaText?.let { add(context.getString(R.string.nav_eta, it)) }
        if (config.showRemaining) {
            info.remainingDurationText?.let { add(it) }
            info.remainingDistance?.let { add(NavFormat.distance(it, config.unit, labels(), context.resources.configuration.locales[0])) }
        }
    }

    /** How far [distance] is, in the chosen unit, for screens that lay out the words themselves. */
    fun distanceText(distance: NavDistance, config: NavConfig): String =
        NavFormat.distance(distance, config.unit, labels(), context.resources.configuration.locales[0])

    /** The speed and its unit, for screens that place it themselves; null when it is not known. */
    fun speedTexts(kmh: Float?, config: NavConfig): Pair<String, String>? = NavFormat.speed(kmh, config.unit, labels())

    private fun labels() = NavUnitLabels(
        m = context.getString(R.string.nav_unit_m),
        km = context.getString(R.string.nav_unit_km),
        ft = context.getString(R.string.nav_unit_ft),
        mi = context.getString(R.string.nav_unit_mi),
        kmh = context.getString(R.string.nav_unit_kmh),
        mph = context.getString(R.string.nav_unit_mph)
    )

    private companion object {
        const val LINE = 1.28f
        const val MIN_SHRINK = 0.7f
        val SCALES = floatArrayOf(1f, 0.85f, 0.7f)
        /** Below this the turn itself needs all the height, in dp. */
        const val LANES_FROM = 120f
        const val OVER_KMH = 3
    }
}
