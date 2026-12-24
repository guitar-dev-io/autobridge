package dev.autobridge.car

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import dev.autobridge.obd.CellKind
import dev.autobridge.obd.ColorMode
import dev.autobridge.obd.DialStyle
import dev.autobridge.obd.Gauge
import dev.autobridge.obd.GaugeCarLayout
import dev.autobridge.obd.GaugeCell
import dev.autobridge.obd.GaugeFormat
import dev.autobridge.obd.GaugePage
import dev.autobridge.obd.GaugeSpec
import dev.autobridge.obd.GaugeStyle
import dev.autobridge.obd.Heading
import dev.autobridge.obd.Telemetry
import dev.autobridge.obd.TileStyle
import dev.autobridge.obd.Zone
import dev.autobridge.obd.ZoneColors
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Draws the gauges: a card per gauge, its value, and a one-line header with the page and the
 * connection state. Used on the car surface and, with sample values, in the phone's preview.
 *
 * Surfaces, text, the accent, card shape and corner radius all come from [HomeDashboardLook], the
 * same look the car home is drawn with, so a gauge page follows the app's theme (dark, light, card
 * style, text size) instead of carrying colours of its own. Only the state colours are its own, and
 * those are darkened on a light theme so they still read. How a dial or tile is drawn, and which
 * colours carry the state, is the [GaugeStyle] the user chose.
 *
 * Plain canvas work with no state besides the paints; the caller decides what to show and when.
 */
internal class GaugeCarRenderer(private val labelOf: (Gauge) -> String) {

    class Frame(
        val telemetry: Telemetry,
        val nowMs: Long,
        val imperial: Boolean,
        val page: GaugePage,
        val pageIndex: Int,
        val pageCount: Int,
        val pageTitle: String,
        val status: String,
        /** Shown in a bar above the gauges when there is nothing to show yet, e.g. "choose an adapter". */
        val notice: String?,
        /** The worst reading right now, e.g. "Coolant 108 °C", or null while everything is fine. */
        val alert: String?,
        val density: Float,
        val style: GaugeStyle,
        val look: HomeDashboardLook,
    )

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG)
    private val value = Paint(Paint.ANTI_ALIAS_FLAG)
    private val faces = CarTypefaces()
    private val box = RectF()

    fun draw(canvas: Canvas, area: RectF, frame: Frame) {
        canvas.drawColor(frame.look.background)
        faces.update(frame.look.font, frame.look.thai)
        label.typeface = faces.regular
        value.typeface = faces.bold
        // The notice takes its own row, so it never covers a dial.
        val noticeRow = if (frame.notice == null) 0f else (NOTICE_DP + NOTICE_GAP_DP) * frame.density
        val layout = GaugeCarLayout.compute(area.left, area.top + noticeRow, area.right, area.bottom, frame.density, frame.page)
        drawHeader(canvas, area, layout.headerHeight, frame)
        for (cell in layout.cells) {
            val reading = frame.telemetry.value(cell.gauge, frame.nowMs)
            when (cell.kind) {
                CellKind.DIAL ->
                    if (cell.gauge == Gauge.COMPASS) drawCompass(canvas, cell, reading, frame) else drawDial(canvas, cell, reading, frame)
                CellKind.TILE -> drawTile(canvas, cell, reading, frame)
            }
        }
        frame.notice?.let { drawNotice(canvas, area, area.top + layout.headerHeight + NOTICE_GAP_DP * frame.density, it, frame) }
    }

    // --- Colours -------------------------------------------------------------------------------

    private fun danger(look: HomeDashboardLook) = look.hue(ZoneColors.DANGER)

    /** The colour of a reading in [zone] (null: no reading) under the chosen colour mode. */
    private fun stateColor(frame: Frame, zone: Zone?): Int {
        val look = frame.look
        if (zone == null) return look.textTertiary
        if (zone == Zone.DANGER) return danger(look)
        return when (frame.style.color) {
            ColorMode.ZONES -> look.hue(ZoneColors.of(zone))
            ColorMode.ACCENT -> look.accent
            ColorMode.MONO -> look.textPrimary
        }
    }

    private fun zoneOf(gauge: Gauge, reading: Float?): Zone? =
        if (reading == null) null else runCatching { GaugeSpec.of(gauge).zone(reading) }.getOrNull()

    /** Text size as the user and the theme want it: the style's multiplier and the car text scale, capped. */
    private fun textMul(frame: Frame): Float = frame.style.size.scale * frame.look.textScale.coerceIn(0.9f, 1.3f)

    // --- Header --------------------------------------------------------------------------------

    private fun drawHeader(canvas: Canvas, area: RectF, height: Float, frame: Frame) {
        val look = frame.look
        // The title and the status each keep to their side of the page dots, on a narrow screen too.
        val dot = height * 0.12f
        val total = frame.pageCount
        val side = area.width() / 2f - (total * 2.2f + 2f) * dot
        val baseline = area.top + height * 0.72f
        label.color = look.textPrimary
        label.typeface = faces.bold
        label.textAlign = Paint.Align.LEFT
        fit(label, frame.pageTitle, side, height * 0.62f)
        canvas.drawText(frame.pageTitle, area.left, baseline, label)
        label.typeface = faces.regular
        label.textAlign = Paint.Align.RIGHT
        if (frame.alert != null) {
            label.color = danger(look)
            label.typeface = faces.bold
            fit(label, "! ${frame.alert}", side, height * 0.62f)
            canvas.drawText("! ${frame.alert}", area.right, baseline, label)
        } else {
            label.color = look.textSecondary
            fit(label, frame.status, side, height * 0.62f)
            canvas.drawText(frame.status, area.right, baseline, label)
        }
        label.typeface = faces.regular
        label.textAlign = Paint.Align.LEFT

        // Page dots, centred.
        var x = (area.left + area.right) / 2f - (total - 1) * dot * 2.2f
        for (i in 0 until total) {
            fill.color = if (i == frame.pageIndex) look.textPrimary else look.textTertiary
            canvas.drawCircle(x, area.top + height * 0.5f, dot, fill)
            x += dot * 4.4f
        }
    }

    private fun drawCard(canvas: Canvas, cell: GaugeCell, radius: Float, outline: Int?, frame: Frame) {
        val look = frame.look
        box.set(cell.left, cell.top, cell.right, cell.bottom)
        fill.color = look.card
        canvas.drawRoundRect(box, radius, radius, fill)
        if (look.hasCardEdge) {
            stroke.color = look.cardEdge
            stroke.strokeWidth = frame.density
            canvas.drawRoundRect(box, radius, radius, stroke)
        }
        if (outline != null) {
            stroke.color = outline
            stroke.strokeWidth = 2.5f * frame.density
            canvas.drawRoundRect(box, radius, radius, stroke)
        }
    }

    // --- Dials ---------------------------------------------------------------------------------

    private fun drawDial(canvas: Canvas, cell: GaugeCell, reading: Float?, frame: Frame) {
        val look = frame.look
        val spec = GaugeSpec.of(cell.gauge)
        val zone = zoneOf(cell.gauge, reading)
        val color = stateColor(frame, zone)
        drawCard(canvas, cell, look.cardRadius * frame.density, if (zone == Zone.DANGER) color else null, frame)

        val size = min(cell.width, cell.height)
        val mul = textMul(frame)
        val shown = if (reading == null) "—" else GaugeFormat.text(cell.gauge, reading, frame.imperial)
        val unit = GaugeFormat.unit(cell.gauge, frame.imperial)
        val fraction = if (reading == null) null else spec.fraction(reading)
        val cx = (cell.left + cell.right) / 2f
        val cy = (cell.top + cell.bottom) / 2f
        val thickness = size * 0.075f
        val radius = size / 2f - thickness * 1.6f
        // The preset may draw the scale thinner or square-ended; where everything sits stays the same.
        val arc = thickness * look.style.arcScale
        val name = labelOf(cell.gauge)

        value.color = if (reading == null) look.textTertiary else look.textPrimary
        value.textAlign = Paint.Align.CENTER
        label.textAlign = Paint.Align.CENTER
        label.color = look.textSecondary

        when (frame.style.dial) {
            DialStyle.ARC, DialStyle.RING -> {
                val ring = frame.style.dial == DialStyle.RING
                // An open arc leaves room for the name in its gap; a full ring gives up a band for it.
                val nameBand = if (ring) size * 0.085f * mul * 1.5f else 0f
                val radius = radius - nameBand / 2f
                val cy = cy - nameBand / 2f
                box.set(cx - radius, cy - radius, cx + radius, cy + radius)
                stroke.strokeWidth = arc
                stroke.color = look.progressTrack
                if (look.style.buttArc) stroke.strokeCap = Paint.Cap.BUTT
                val start = if (ring) -90f else 135f
                val sweep = if (ring) 360f else 270f
                canvas.drawArc(box, start, sweep, false, stroke)
                if (fraction != null) {
                    stroke.color = color
                    canvas.drawArc(box, start, sweep * fraction, false, stroke)
                }
                stroke.strokeCap = Paint.Cap.ROUND
                if (look.style.arcTicks) drawTicks(canvas, cx, cy, radius - arc, size, start, sweep, look)
                // A closed ring also has its line below the unit, so large text stops at what fits inside.
                fit(value, shown, radius * 1.5f, min(size * 0.30f * mul, if (ring) radius * 0.95f else Float.MAX_VALUE))
                canvas.drawText(shown, cx, cy + value.textSize * 0.2f, value)
                label.textSize = min(size * 0.085f * mul, if (ring) radius * 0.29f else Float.MAX_VALUE)
                canvas.drawText(unit, cx, cy + value.textSize * 0.2f + label.textSize * 1.4f, label)
                label.textSize = size * 0.085f * mul
                canvas.drawText(name, cx, cell.bottom - thickness * 0.8f, label)
            }
            DialStyle.NEEDLE -> {
                box.set(cx - radius, cy - radius, cx + radius, cy + radius)
                stroke.strokeWidth = arc * 0.7f
                stroke.color = look.progressTrack
                if (look.style.buttArc) stroke.strokeCap = Paint.Cap.BUTT
                canvas.drawArc(box, 135f, 270f, false, stroke)
                stroke.strokeCap = Paint.Cap.ROUND
                if (look.style.arcTicks) drawTicks(canvas, cx, cy, radius - arc, size, 135f, 270f, look)
                if (fraction != null) {
                    val angle = Math.toRadians((135f + 270f * fraction).toDouble())
                    stroke.color = color
                    stroke.strokeWidth = thickness * 0.55f
                    canvas.drawLine(
                        cx, cy,
                        cx + (radius * 0.86f * cos(angle)).toFloat(),
                        cy + (radius * 0.86f * sin(angle)).toFloat(),
                        stroke
                    )
                }
                fill.color = color
                canvas.drawCircle(cx, cy, thickness * 0.9f, fill)
                fit(value, shown, radius * 1.3f, size * 0.20f * mul)
                // Larger digits start below the hub instead of running up into it.
                val belowHub = cy + thickness * 0.9f + value.textSize * DIGIT_HEIGHT + size * 0.01f
                canvas.drawText(shown, cx, max(cy + radius * 0.6f, belowHub), value)
                label.textSize = size * 0.075f * mul
                canvas.drawText("$name  $unit", cx, cell.bottom - thickness * 0.8f, label)
            }
            DialStyle.DIGITAL -> {
                val pad = size * 0.1f
                label.textSize = size * 0.09f * mul
                fit(label, name, cell.width - pad * 2f, label.textSize)
                canvas.drawText(name, cx, cell.top + pad + label.textSize * 0.85f, label)
                // Past this the digits, the unit and the bar no longer fit under the name.
                val stackMul = min(mul, 1.2f)
                fit(value, shown, cell.width - pad * 2f, size * 0.46f * stackMul)
                label.textSize = size * 0.10f * stackMul
                val unitBaseline = min(
                    cy + value.textSize * 0.3f + label.textSize * 1.5f,
                    cell.bottom - pad - size * 0.045f - label.textSize * 0.3f
                )
                canvas.drawText(shown, cx, min(cy + value.textSize * 0.3f, unitBaseline - label.textSize * 1.15f), value)
                canvas.drawText(unit, cx, unitBaseline, label)
                if (fraction != null) {
                    val barHeight = size * 0.045f
                    val barTop = cell.bottom - pad - barHeight
                    val full = cell.width - pad * 2f
                    box.set(cell.left + pad, barTop, cell.left + pad + full, barTop + barHeight)
                    fill.color = look.progressTrack
                    canvas.drawRoundRect(box, barHeight, barHeight, fill)
                    box.right = cell.left + pad + full * fraction
                    fill.color = color
                    canvas.drawRoundRect(box, barHeight, barHeight, fill)
                }
            }
        }
        label.textAlign = Paint.Align.LEFT
    }

    /** Ten marks inside the scale, every fifth one longer, for a preset that asks for them. */
    private fun drawTicks(canvas: Canvas, cx: Float, cy: Float, outer: Float, size: Float, start: Float, sweep: Float, look: HomeDashboardLook) {
        stroke.color = look.textTertiary
        // A full ring's last mark would fall on its first.
        val last = if (sweep >= 360f) TICKS - 1 else TICKS
        for (i in 0..last) {
            val major = i % 5 == 0
            val angle = Math.toRadians((start + sweep * i / TICKS).toDouble())
            val inner = outer - size * if (major) 0.035f else 0.02f
            stroke.strokeWidth = size * if (major) 0.012f else 0.006f
            canvas.drawLine(
                cx + (outer * cos(angle)).toFloat(), cy + (outer * sin(angle)).toFloat(),
                cx + (inner * cos(angle)).toFloat(), cy + (inner * sin(angle)).toFloat(), stroke
            )
        }
    }

    /** A compass card that turns under a fixed mark at the top, with the heading in the middle. */
    private fun drawCompass(canvas: Canvas, cell: GaugeCell, reading: Float?, frame: Frame) {
        val look = frame.look
        drawCard(canvas, cell, look.cardRadius * frame.density, null, frame)
        val size = min(cell.width, cell.height)
        val mul = textMul(frame)
        val cx = (cell.left + cell.right) / 2f
        val cy = (cell.top + cell.bottom) / 2f
        val radius = size * 0.36f
        stroke.color = look.progressTrack
        stroke.strokeWidth = size * 0.012f
        canvas.drawCircle(cx, cy, radius, stroke)
        value.textAlign = Paint.Align.CENTER
        label.textAlign = Paint.Align.CENTER
        if (reading != null) {
            for (step in 0 until 24) {
                val angle = Math.toRadians((step * 15f - reading).toDouble())
                val dx = sin(angle).toFloat()
                val dy = -cos(angle).toFloat()
                if (step % 6 == 0) {
                    label.color = if (step == 0) look.accent else look.textPrimary
                    label.textSize = size * 0.09f
                    canvas.drawText(Heading.POINTS[step / 3], cx + dx * radius * 0.8f, cy + dy * radius * 0.8f + label.textSize * 0.35f, label)
                } else {
                    stroke.color = look.textTertiary
                    canvas.drawLine(cx + dx * radius * 0.9f, cy + dy * radius * 0.9f, cx + dx * radius, cy + dy * radius, stroke)
                }
            }
            stroke.color = look.accent
            stroke.strokeWidth = size * 0.025f
            canvas.drawLine(cx, cy - radius * 1.14f, cx, cy - radius * 0.98f, stroke)
        }
        val shown = if (reading == null) "—" else GaugeFormat.text(cell.gauge, reading, frame.imperial) + "°"
        value.color = if (reading == null) look.textTertiary else look.textPrimary
        fit(value, shown, radius * 1.05f, size * 0.15f * mul)
        canvas.drawText(shown, cx, cy + value.textSize * 0.35f, value)
        label.color = look.textSecondary
        label.textSize = size * 0.07f * mul
        canvas.drawText(labelOf(cell.gauge), cx, cell.bottom - size * 0.035f, label)
        label.textAlign = Paint.Align.LEFT
    }

    // --- Tiles ---------------------------------------------------------------------------------

    private fun drawTile(canvas: Canvas, cell: GaugeCell, reading: Float?, frame: Frame) {
        val look = frame.look
        val zone = zoneOf(cell.gauge, reading)
        val color = stateColor(frame, zone)
        drawCard(canvas, cell, look.tileRadius * frame.density, if (zone == Zone.DANGER) color else null, frame)
        val pad = min(cell.width, cell.height) * 0.1f
        // Text is sized from this, not from the height alone: a tile taller than it is wide would
        // otherwise get a name too big for its width and a number with no width left at all.
        val base = GaugeCarLayout.textBase(cell.width, cell.height) * textMul(frame)
        val tileStyle = frame.style.tile
        val stripe = if (tileStyle == TileStyle.STRIPE) pad * 0.45f else 0f
        val left = cell.left + pad + if (stripe > 0f) stripe + pad * 0.6f else 0f
        val inner = cell.right - pad - left

        if (stripe > 0f) {
            box.set(cell.left + pad, cell.top + pad, cell.left + pad + stripe, cell.bottom - pad)
            fill.color = color
            canvas.drawRoundRect(box, stripe, stripe, fill)
        }

        val name = labelOf(cell.gauge)
        label.color = look.textSecondary
        label.textAlign = Paint.Align.LEFT
        fit(label, name, inner, base * 0.2f)
        canvas.drawText(name, left, cell.top + pad + label.textSize * 0.85f, label)
        val nameBottom = cell.top + pad + label.textSize * 1.15f

        val shown = if (reading == null) "—" else GaugeFormat.text(cell.gauge, reading, frame.imperial)
        val unit = GaugeFormat.unit(cell.gauge, frame.imperial)
        label.textSize = base * 0.14f
        val unitWidth = label.measureText(unit)
        fit(value, shown, (inner - unitWidth - pad * 0.4f).coerceAtLeast(base * 0.3f), base * 0.46f)
        value.color = if (reading == null) look.textTertiary else color
        value.textAlign = Paint.Align.LEFT
        val baseline = cell.bottom - pad - base * (if (tileStyle == TileStyle.BAR) 0.12f else 0.05f)
        // Large text: the number gives way before it runs up into the name.
        value.textSize = min(value.textSize, ((baseline - nameBottom) / DIGIT_HEIGHT).coerceAtLeast(1f))
        canvas.drawText(shown, left, baseline, value)
        canvas.drawText(unit, left + value.measureText(shown) + pad * 0.4f, baseline, label)

        // A thin bar along the bottom: how far along the gauge's own range the value is.
        if (tileStyle == TileStyle.BAR && reading != null) {
            // From the same measure as the text: a tall tile's bar would otherwise grow into the number.
            val barHeight = GaugeCarLayout.textBase(cell.width, cell.height) * 0.05f
            val barTop = cell.bottom - pad * 0.55f - barHeight
            box.set(left, barTop, left + inner, barTop + barHeight)
            fill.color = look.progressTrack
            canvas.drawRoundRect(box, barHeight, barHeight, fill)
            box.right = left + inner * GaugeSpec.of(cell.gauge).fraction(reading)
            fill.color = color
            canvas.drawRoundRect(box, barHeight, barHeight, fill)
        }
    }

    private fun drawNotice(canvas: Canvas, area: RectF, top: Float, notice: String, frame: Frame) {
        val look = frame.look
        val height = NOTICE_DP * frame.density
        val radius = height / 2f
        box.set(area.left, top, area.right, top + height)
        fill.color = look.accentSoft
        canvas.drawRoundRect(box, radius, radius, fill)
        label.color = look.textPrimary
        label.textAlign = Paint.Align.CENTER
        fit(label, notice, area.width() - radius * 2f, 20f * frame.density)
        canvas.drawText(notice, (area.left + area.right) / 2f, box.centerY() - (label.ascent() + label.descent()) / 2f, label)
        label.textAlign = Paint.Align.LEFT
    }

    /** Sets [paint]'s size to [preferred], shrunk until [text] fits in [maxWidth]. */
    private fun fit(paint: Paint, text: String, maxWidth: Float, preferred: Float) {
        paint.textSize = preferred
        val measured = paint.measureText(text)
        if (measured > maxWidth && measured > 0f) paint.textSize = preferred * maxWidth / measured
    }

    private companion object {
        /** Divisions of a dial's scale when the preset marks them. */
        const val TICKS = 10

        /** How tall the digits stand, as a share of their text size. */
        const val DIGIT_HEIGHT = 0.74f
        const val NOTICE_DP = 48f
        const val NOTICE_GAP_DP = 10f
    }
}
