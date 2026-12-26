package dev.autobridge.car

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import dev.autobridge.obd.CellKind
import dev.autobridge.obd.ColorMode
import dev.autobridge.obd.DialStyle
import dev.autobridge.obd.Gauge
import dev.autobridge.obd.GaugeCarLayout
import dev.autobridge.obd.GaugeCell
import dev.autobridge.obd.GaugeFormat
import dev.autobridge.obd.GaugePage
import dev.autobridge.obd.GaugeScale
import dev.autobridge.obd.GaugeSpec
import dev.autobridge.obd.GaugeStyle
import dev.autobridge.obd.Heading
import dev.autobridge.obd.Telemetry
import dev.autobridge.obd.PageLayout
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
    private val path = Path()

    fun draw(canvas: Canvas, area: RectF, frame: Frame) {
        canvas.drawColor(frame.look.background)
        faces.update(frame.look.font, frame.look.thai)
        label.typeface = faces.regular
        value.typeface = faces.bold
        // The notice takes its own row, so it never covers a dial.
        val noticeRow = if (frame.notice == null) 0f else (NOTICE_DP + NOTICE_GAP_DP) * frame.density
        val layout = GaugeCarLayout.compute(area.left, area.top + noticeRow, area.right, area.bottom, frame.density, frame.page, frame.style.dial.straight)
        drawHeader(canvas, area, layout.headerHeight, frame)
        if (frame.page.layout == PageLayout.DASH) drawDash(canvas, layout.cells, frame)
        else for (cell in layout.cells) {
            val reading = frame.telemetry.value(cell.gauge, frame.nowMs)
            when (cell.kind) {
                CellKind.DIAL ->
                    if (cell.gauge == Gauge.COMPASS) drawCompass(canvas, cell, reading, frame) else drawDial(canvas, cell, reading, frame)
                CellKind.TILE -> drawTile(canvas, cell, reading, frame)
            }
        }
        frame.notice?.let { drawNotice(canvas, area, area.top + layout.headerHeight + NOTICE_GAP_DP * frame.density, it, frame) }
    }

    /** One gauge on its own, with no header or background: for a widget that holds a single reading. */
    fun drawCell(canvas: Canvas, cell: GaugeCell, frame: Frame) {
        faces.update(frame.look.font, frame.look.thai)
        label.typeface = faces.regular
        value.typeface = faces.bold
        val reading = frame.telemetry.value(cell.gauge, frame.nowMs)
        when {
            cell.kind == CellKind.TILE -> drawTile(canvas, cell, reading, frame)
            cell.gauge == Gauge.COMPASS -> drawCompass(canvas, cell, reading, frame)
            else -> drawDial(canvas, cell, reading, frame)
        }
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
        val dialName = readable(size * 0.085f * mul, MIN_NAME_DP * frame.density, size * 0.12f)

        value.color = if (reading == null) look.textTertiary else look.textPrimary
        value.textAlign = Paint.Align.CENTER
        label.textAlign = Paint.Align.CENTER
        label.color = look.textSecondary

        when (frame.style.dial) {
            DialStyle.ARC, DialStyle.RING -> {
                val ring = frame.style.dial == DialStyle.RING
                // An open arc leaves room for the name in its gap; a full ring gives up a band for it.
                val nameBand = if (ring) dialName * 1.5f else 0f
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
                val unitSize = readable(size * 0.085f * mul, MIN_UNIT_DP * frame.density, size * 0.12f)
                label.textSize = min(unitSize, if (ring) radius * 0.29f else Float.MAX_VALUE)
                canvas.drawText(unit, cx, cy + value.textSize * 0.2f + label.textSize * 1.4f, label)
                label.textSize = dialName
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
                val line = "$name  $unit"
                fit(label, line, cell.width * 0.94f, readable(size * 0.075f * mul, MIN_NAME_DP * frame.density, size * 0.10f))
                canvas.drawText(line, cx, cell.bottom - thickness * 0.8f, label)
            }
            DialStyle.SPORT -> {
                // Laid out in rows from the card's own height, so a wide card gets a long bar.
                val pad = size * 0.09f
                val left = cell.left + pad
                val right = cell.right - pad
                val top = cy - size / 2f + pad
                val bottom = cy + size / 2f - pad
                val rows = bottom - top
                drawRamp(canvas, left, right, top, top + rows * 0.36f, RAMP_SEGMENTS, 0.38f, spec, reading, frame)
                label.textAlign = Paint.Align.LEFT
                val nameSize = size * 0.085f * mul
                val marker = nameSize * 0.75f
                fit(label, name, (right - left) * 0.95f - marker * 1.6f, nameSize)
                slanted(left, bottom - marker, marker * 0.55f, marker)
                fill.color = color
                canvas.drawPath(path, fill)
                canvas.drawText(name, left + marker * 1.5f, bottom, label)
                // The number stands on the right like a race dash, its unit after it.
                label.textSize = size * 0.09f * mul
                val unitWidth = label.measureText(unit)
                val digitsTop = top + rows * 0.36f + rows * 0.07f
                val digitsBottom = bottom - nameSize * 1.45f
                val lean = (digitsBottom - digitsTop) * SPORT_LEAN
                value.textSkewX = -SPORT_LEAN
                value.textAlign = Paint.Align.RIGHT
                fit(value, shown, right - left - unitWidth - pad * 0.4f - lean, (digitsBottom - digitsTop) / DIGIT_HEIGHT)
                canvas.drawText(shown, right - unitWidth - pad * 0.4f - value.textSize * DIGIT_HEIGHT * SPORT_LEAN, digitsBottom, value)
                value.textSkewX = 0f
                label.textAlign = Paint.Align.RIGHT
                canvas.drawText(unit, right, digitsBottom, label)
            }
            DialStyle.SEGMENTS -> {
                stroke.strokeCap = Paint.Cap.BUTT
                stroke.strokeWidth = arc * 1.35f
                box.set(cx - radius, cy - radius, cx + radius, cy + radius)
                drawSegments(SEGMENTS, fraction, look.progressTrack, color) { i, _ ->
                    val step = 270f / SEGMENTS
                    canvas.drawArc(box, 135f + step * (i + SEGMENT_GAP / 2f), step * (1f - SEGMENT_GAP), false, stroke)
                }
                stroke.strokeCap = Paint.Cap.ROUND
                drawCentre(canvas, shown, unit, name, cx, cy, radius, size * mul, cell.bottom - thickness * 0.8f)
            }
            DialStyle.CLASSIC -> {
                drawScale(canvas, cell.gauge, spec, cx, cy, radius + thickness * 0.4f, size, frame)
                if (fraction != null) {
                    // Stops short of the numbers, so it never covers the one it points at.
                    val angle = Math.toRadians((135f + 270f * fraction).toDouble())
                    val dx = cos(angle).toFloat()
                    val dy = sin(angle).toFloat()
                    stroke.color = color
                    stroke.strokeWidth = thickness * 0.4f
                    canvas.drawLine(cx - dx * radius * 0.16f, cy - dy * radius * 0.16f, cx + dx * radius * 0.68f, cy + dy * radius * 0.68f, stroke)
                }
                fill.color = color
                canvas.drawCircle(cx, cy, thickness * 0.75f, fill)
                fit(value, shown, radius * 0.8f, size * 0.15f * mul)
                canvas.drawText(shown, cx, cy + thickness * 1.1f + value.textSize * DIGIT_HEIGHT + size * 0.03f, value)
                fit(label, "$name  $unit", cell.width * 0.9f, size * 0.075f * mul)
                canvas.drawText("$name  $unit", cx, cell.bottom - thickness * 0.8f, label)
            }
            DialStyle.HALF -> {
                // Half a circle is twice as wide as tall, so it can use the width of a wide card.
                val nameSize = size * 0.085f * mul
                val below = nameSize * 2.2f
                val r = min(cell.width / 2f - thickness * 1.6f, cell.height - below - thickness * 2.4f)
                val base = (cell.top + cell.bottom - below + r) / 2f
                box.set(cx - r, base - r, cx + r, base + r)
                stroke.strokeWidth = arc * 1.2f
                stroke.color = look.progressTrack
                if (look.style.buttArc) stroke.strokeCap = Paint.Cap.BUTT
                canvas.drawArc(box, 180f, 180f, false, stroke)
                if (fraction != null) {
                    stroke.color = color
                    canvas.drawArc(box, 180f, 180f * fraction, false, stroke)
                }
                stroke.strokeCap = Paint.Cap.ROUND
                fit(value, shown, r * 1.35f, min(r * 0.62f * mul, r * 0.8f))
                canvas.drawText(shown, cx, base, value)
                fit(label, "$name  $unit", cell.width * 0.9f, nameSize)
                canvas.drawText("$name  $unit", cx, base + thickness * 0.6f + label.textSize * 1.4f, label)
            }
            DialStyle.COLUMN -> {
                val pad = size * 0.1f
                val barWidth = size * 0.17f
                val top = cell.top + pad
                val bottom = cell.bottom - pad
                // The bar and the text are centred as one block, so a wide card is not lopsided.
                val block = min(cell.width - pad * 2f, size * 1.15f)
                val barLeft = cx - block / 2f
                val step = (bottom - top) / COLUMN_STEPS
                val corner = min(barWidth, step) * 0.2f
                drawSegments(COLUMN_STEPS, fraction, look.progressTrack, color) { i, paint ->
                    val y = bottom - step * i
                    box.set(barLeft, y - step * (1f - SEGMENT_GAP), barLeft + barWidth, y)
                    fill.color = paint
                    canvas.drawRoundRect(box, corner, corner, fill)
                }
                val textLeft = barLeft + barWidth + pad * 0.8f
                val room = cx + block / 2f - textLeft
                value.textAlign = Paint.Align.LEFT
                label.textAlign = Paint.Align.LEFT
                fit(label, name, room, size * 0.1f * mul)
                canvas.drawText(name, textLeft, top + label.textSize * 0.95f, label)
                fit(value, shown, room, size * 0.36f * mul)
                val baseline = cy + value.textSize * DIGIT_HEIGHT / 2f
                canvas.drawText(shown, textLeft, baseline, value)
                label.textSize = size * 0.09f * mul
                canvas.drawText(unit, textLeft, baseline + label.textSize * 1.4f, label)
            }
            DialStyle.DIGITAL -> {
                val pad = size * 0.1f
                fit(label, name, cell.width - pad * 2f, readable(size * 0.09f * mul, MIN_NAME_DP * frame.density, size * 0.12f))
                canvas.drawText(name, cx, cell.top + pad + label.textSize * 0.85f, label)
                // Past this the digits, the unit and the bar no longer fit under the name.
                val stackMul = min(mul, 1.2f)
                fit(value, shown, cell.width - pad * 2f, size * 0.46f * stackMul)
                label.textSize = readable(size * 0.10f * stackMul, MIN_UNIT_DP * frame.density, size * 0.12f)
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

    /** Runs [draw] for each of [count] blocks with its colour, also set on [stroke]: lit up to [fraction]. */
    private inline fun drawSegments(count: Int, fraction: Float?, off: Int, on: Int, draw: (index: Int, color: Int) -> Unit) {
        val lit = GaugeScale.lit(fraction, count)
        for (i in 0 until count) {
            val color = if (i < lit) on else off
            stroke.color = color
            draw(i, color)
        }
    }

    /** Puts a block leaning to the right, [width] by [height], into [path]. */
    private fun slanted(left: Float, top: Float, width: Float, height: Float) {
        val lean = height * SPORT_LEAN
        path.rewind()
        path.moveTo(left, top + height)
        path.lineTo(left + lean, top)
        path.lineTo(left + lean + width, top)
        path.lineTo(left + width, top + height)
        path.close()
    }

    /**
     * A race dash's bar: leaning blocks that grow from [startHeight] (a share of the full height) to
     * the right. The blocks past the safe range keep their own warning colour, dimmed until they are
     * reached, so the driver sees the red line coming; in the danger zone every lit block is red.
     */
    private fun drawRamp(
        canvas: Canvas, left: Float, right: Float, top: Float, bottom: Float,
        count: Int, startHeight: Float, spec: GaugeSpec, reading: Float?, frame: Frame,
    ) {
        val zone = zoneOf(spec.gauge, reading)
        val safeMax = spec.zones?.takeIf { it.highIsBad }?.safeMax ?: Float.MAX_VALUE
        val overSafe = reading != null && reading > safeMax
        val base = stateColor(frame, if (overSafe) Zone.NORMAL else zone ?: Zone.NORMAL)
        val lit = GaugeScale.lit(reading?.let { spec.fraction(it) }, count)
        val full = bottom - top
        val step = (right - left - full * SPORT_LEAN) / count
        for (i in 0 until count) {
            val height = full * (startHeight + (1f - startHeight) * i / (count - 1))
            val at = spec.min + (spec.max - spec.min) * (i + 0.5f) / count
            val warning = if (at > safeMax) stateColor(frame, spec.zone(at)) else null
            fill.color = when {
                i < lit -> if (zone == Zone.DANGER) danger(frame.look) else warning ?: base
                warning != null -> (warning and 0x00FFFFFF) or (RAMP_WARNING_ALPHA shl 24)
                else -> frame.look.progressTrack
            }
            slanted(left + step * i, bottom - height, step * (1f - SEGMENT_GAP), height)
            canvas.drawPath(path, fill)
        }
    }

    /** The value and its unit in the middle of an open arc, the name in its gap. */
    private fun drawCentre(canvas: Canvas, shown: String, unit: String, name: String, cx: Float, cy: Float, radius: Float, textSize: Float, nameBaseline: Float) {
        fit(value, shown, radius * 1.45f, textSize * 0.30f)
        canvas.drawText(shown, cx, cy + value.textSize * 0.2f, value)
        label.textSize = textSize * 0.085f
        canvas.drawText(unit, cx, cy + value.textSize * 0.2f + label.textSize * 1.4f, label)
        canvas.drawText(name, cx, nameBaseline, label)
    }

    /** A printed scale: numbers at round steps, marks between them, and the danger range in red. */
    private fun drawScale(canvas: Canvas, gauge: Gauge, spec: GaugeSpec, cx: Float, cy: Float, outer: Float, size: Float, frame: Frame, showFactor: Boolean = true) {
        val look = frame.look
        fun angle(fraction: Float) = Math.toRadians((135f + 270f * fraction).toDouble())
        fun mark(fraction: Float, length: Float, width: Float) {
            val a = angle(fraction)
            val dx = cos(a).toFloat()
            val dy = sin(a).toFloat()
            stroke.strokeWidth = width
            canvas.drawLine(cx + dx * outer, cy + dy * outer, cx + dx * (outer - length), cy + dy * (outer - length), stroke)
        }
        // The range is read from the zones themselves, so a low danger (battery) is marked as well.
        stroke.strokeCap = Paint.Cap.BUTT
        stroke.strokeWidth = size * 0.022f
        box.set(cx - outer, cy - outer, cx + outer, cy + outer)
        for (i in 0 until BAND_STEPS) {
            val at = spec.min + (spec.max - spec.min) * (i + 0.5f) / BAND_STEPS
            stroke.color = if (spec.zone(at) == Zone.DANGER) danger(look) else look.progressTrack
            canvas.drawArc(box, 135f + 270f * i / BAND_STEPS, 270f / BAND_STEPS + 0.3f, false, stroke)
        }
        val low = GaugeFormat.convert(gauge, spec.min, frame.imperial)
        val high = GaugeFormat.convert(gauge, spec.max, frame.imperial)
        val scale = GaugeScale.of(low, high)
        label.color = look.textPrimary
        label.textAlign = Paint.Align.CENTER
        label.textSize = size * 0.062f * frame.look.textScale.coerceIn(0.9f, 1.15f)
        for (tick in scale.ticks) {
            val fraction = (tick.value - low) / (high - low)
            stroke.color = if (tick.major) look.textPrimary else look.textTertiary
            mark(fraction, size * if (tick.major) 0.055f else 0.03f, size * if (tick.major) 0.013f else 0.007f)
            if (tick.major) {
                val a = angle(fraction)
                val at = outer - size * 0.105f
                canvas.drawText(tick.text, cx + (at * cos(a)).toFloat(), cy + (at * sin(a)).toFloat() + label.textSize * 0.36f, label)
            }
        }
        if (scale.thousands && showFactor) {
            label.color = look.textSecondary
            label.textSize = size * 0.05f
            canvas.drawText("×1000", cx, cy - outer * 0.32f, label)
        }
        label.color = look.textSecondary
        stroke.strokeCap = Paint.Cap.ROUND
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

    // --- Dash ----------------------------------------------------------------------------------

    /** Every gauge of the page in one face: the first as its scale, the second large in the middle. */
    private fun drawDash(canvas: Canvas, cells: List<GaugeCell>, frame: Frame) {
        val look = frame.look
        fun read(cell: GaugeCell) = frame.telemetry.value(cell.gauge, frame.nowMs)
        val scale = cells[0]
        val centre = cells[1]
        val inset = DASH_INSET_DP * frame.density
        val face = GaugeCell(
            scale.gauge, CellKind.DIAL,
            cells.minOf { it.left } - inset, cells.minOf { it.top } - inset,
            cells.maxOf { it.right } + inset, cells.maxOf { it.bottom } + inset,
        )
        val alarm = listOf(scale, centre).any { zoneOf(it.gauge, read(it)) == Zone.DANGER }
        drawCard(canvas, face, look.cardRadius * frame.density, if (alarm) danger(look) else null, frame)
        if (frame.style.dial.straight) drawStraightDash(canvas, scale, centre, read(scale), read(centre), frame)
        else drawRoundDash(canvas, scale, centre, read(scale), read(centre), frame)
        for (cell in cells.drop(2)) drawTile(canvas, cell, read(cell), frame, inFace = true)
    }

    private fun shown(gauge: Gauge, reading: Float?, frame: Frame): String =
        if (reading == null) "—" else GaugeFormat.text(gauge, reading, frame.imperial)

    /** The middle number's colour: plain, unless it is itself in danger. */
    private fun numberColor(gauge: Gauge, reading: Float?, frame: Frame): Int = when {
        reading == null -> frame.look.textTertiary
        zoneOf(gauge, reading) == Zone.DANGER -> danger(frame.look)
        else -> frame.look.textPrimary
    }

    private fun drawStraightDash(canvas: Canvas, scale: GaugeCell, centre: GaugeCell, first: Float?, second: Float?, frame: Frame) {
        val look = frame.look
        val mul = textMul(frame)
        val spec = GaugeSpec.of(scale.gauge)
        val color = stateColor(frame, zoneOf(scale.gauge, first))
        val sport = frame.style.dial == DialStyle.SPORT
        val pad = scale.height * 0.06f
        val left = scale.left + pad
        val right = scale.right - pad

        // The scale's own name and number share a line under its bar.
        val line = scale.height * 0.27f * mul
        val barTop = scale.top + pad
        val barBottom = scale.bottom - line * 1.3f
        val fraction = first?.let { spec.fraction(it) }
        when (frame.style.dial) {
            DialStyle.SPORT -> drawRamp(canvas, left, right, barTop, barBottom, DASH_SEGMENTS, 0.38f, spec, first, frame)
            DialStyle.COLUMN -> {
                val step = (right - left) / DASH_SEGMENTS
                drawSegments(DASH_SEGMENTS, fraction, look.progressTrack, color) { i, paint ->
                    box.set(left + step * i, barTop, left + step * (i + 1f - SEGMENT_GAP), barBottom)
                    fill.color = paint
                    canvas.drawRoundRect(box, step * 0.15f, step * 0.15f, fill)
                }
            }
            else -> {
                val height = (barBottom - barTop) * 0.5f
                val top = barBottom - height
                box.set(left, top, right, barBottom)
                fill.color = look.progressTrack
                canvas.drawRoundRect(box, height / 2f, height / 2f, fill)
                if (fraction != null) {
                    box.right = left + (right - left) * fraction
                    fill.color = color
                    canvas.drawRoundRect(box, height / 2f, height / 2f, fill)
                }
            }
        }
        val baseline = scale.bottom
        label.color = look.textSecondary
        label.textAlign = Paint.Align.LEFT
        fit(label, labelOf(scale.gauge), scale.width * 0.45f, line * 0.72f)
        canvas.drawText(labelOf(scale.gauge), left, baseline, label)
        val unit = GaugeFormat.unit(scale.gauge, frame.imperial)
        label.textAlign = Paint.Align.RIGHT
        label.textSize = line * 0.65f
        canvas.drawText(unit, right, baseline, label)
        value.textAlign = Paint.Align.RIGHT
        value.color = color
        value.textSize = line
        if (sport) value.textSkewX = -SPORT_LEAN
        canvas.drawText(shown(scale.gauge, first, frame), right - label.measureText(unit) - line * 0.35f, baseline, value)

        // The middle number: as large as its place allows, between its name and its unit.
        val cx = (centre.left + centre.right) / 2f
        val small = min(centre.height * 0.12f, centre.width * 0.09f) * mul
        val text = shown(centre.gauge, second, frame)
        value.textAlign = Paint.Align.CENTER
        value.color = numberColor(centre.gauge, second, frame)
        fit(value, text, centre.width * 0.8f, (centre.height - small * 4.2f) / DIGIT_HEIGHT)
        val digits = value.textSize * DIGIT_HEIGHT
        val base = (centre.top + centre.bottom + digits) / 2f + small * 0.15f
        canvas.drawText(text, cx, base, value)
        value.textSkewX = 0f
        label.textAlign = Paint.Align.CENTER
        fit(label, labelOf(centre.gauge), centre.width * 0.9f, small)
        canvas.drawText(labelOf(centre.gauge), cx, base - digits - small * 0.6f, label)
        label.textSize = small
        canvas.drawText(GaugeFormat.unit(centre.gauge, frame.imperial), cx, base + small * 1.35f, label)
    }

    private fun drawRoundDash(canvas: Canvas, scale: GaugeCell, centre: GaugeCell, first: Float?, second: Float?, frame: Frame) {
        val look = frame.look
        val mul = textMul(frame)
        val dial = frame.style.dial
        val spec = GaugeSpec.of(scale.gauge)
        val color = stateColor(frame, zoneOf(scale.gauge, first))
        val fraction = first?.let { spec.fraction(it) }
        val width = centre.width
        val height = centre.bottom - scale.top
        val size = min(width, height)
        val thickness = size * 0.065f
        val radius = size / 2f - thickness * 0.8f
        val arc = thickness * look.style.arcScale
        val cx = (centre.left + centre.right) / 2f
        val cy = (scale.top + centre.bottom) / 2f
        val scaled = dial == DialStyle.CLASSIC || dial == DialStyle.NEEDLE

        when {
            scaled -> {
                drawScale(canvas, scale.gauge, spec, cx, cy, radius, size, frame, showFactor = false)
                if (fraction != null) {
                    // A short hand at the rim: a full one would cross the number in the middle.
                    val angle = Math.toRadians((135f + 270f * fraction).toDouble())
                    val dx = cos(angle).toFloat()
                    val dy = sin(angle).toFloat()
                    stroke.color = color
                    stroke.strokeWidth = thickness * if (dial == DialStyle.NEEDLE) 0.45f else 0.3f
                    val from = radius * if (dial == DialStyle.NEEDLE) 0.84f else 0.5f
                    val to = radius * if (dial == DialStyle.NEEDLE) 1.02f else 0.64f
                    canvas.drawLine(cx + dx * from, cy + dy * from, cx + dx * to, cy + dy * to, stroke)
                }
            }
            dial == DialStyle.SEGMENTS -> {
                stroke.strokeCap = Paint.Cap.BUTT
                stroke.strokeWidth = arc * 1.35f
                box.set(cx - radius, cy - radius, cx + radius, cy + radius)
                val step = 270f / DASH_SEGMENTS
                drawSegments(DASH_SEGMENTS, fraction, look.progressTrack, color) { i, _ ->
                    canvas.drawArc(box, 135f + step * (i + SEGMENT_GAP / 2f), step * (1f - SEGMENT_GAP), false, stroke)
                }
                stroke.strokeCap = Paint.Cap.ROUND
            }
            else -> {
                val (start, sweep) = when (dial) {
                    DialStyle.RING -> -90f to 360f
                    DialStyle.HALF -> 180f to 180f
                    else -> 135f to 270f
                }
                box.set(cx - radius, cy - radius, cx + radius, cy + radius)
                stroke.strokeWidth = arc
                if (look.style.buttArc) stroke.strokeCap = Paint.Cap.BUTT
                stroke.color = look.progressTrack
                canvas.drawArc(box, start, sweep, false, stroke)
                if (fraction != null) {
                    stroke.color = color
                    canvas.drawArc(box, start, sweep * fraction, false, stroke)
                }
                stroke.strokeCap = Paint.Cap.ROUND
            }
        }

        // Middle: the second gauge's name, number and unit; under them the scale's own number.
        val room = radius * if (scaled) 1.1f else 1.4f
        val small = size * 0.055f * mul
        val text = shown(centre.gauge, second, frame)
        value.textAlign = Paint.Align.CENTER
        value.color = numberColor(centre.gauge, second, frame)
        fit(value, text, room, size * 0.27f * mul)
        val base = cy + size * 0.07f
        canvas.drawText(text, cx, base, value)
        label.color = look.textSecondary
        label.textAlign = Paint.Align.CENTER
        fit(label, labelOf(centre.gauge), room * 0.8f, small)
        canvas.drawText(labelOf(centre.gauge), cx, base - value.textSize * DIGIT_HEIGHT - small * 0.7f, label)
        label.textSize = small
        canvas.drawText(GaugeFormat.unit(centre.gauge, frame.imperial), cx, base + small * 1.3f, label)
        value.color = color
        val firstText = shown(scale.gauge, first, frame)
        fit(value, firstText, radius * 0.7f, size * 0.1f * mul)
        val firstBase = cy + size * 0.26f
        canvas.drawText(firstText, cx, firstBase, value)
        val caption = labelOf(scale.gauge) + "  " + GaugeFormat.unit(scale.gauge, frame.imperial)
        fit(label, caption, radius * 0.8f, small * 0.9f)
        canvas.drawText(caption, cx, firstBase + small * 1.25f, label)
    }

    // --- Tiles ---------------------------------------------------------------------------------

    /** [inFace]: part of a dash, whose own card is already behind it. */
    private fun drawTile(canvas: Canvas, cell: GaugeCell, reading: Float?, frame: Frame, inFace: Boolean = false) {
        val look = frame.look
        val zone = zoneOf(cell.gauge, reading)
        val color = stateColor(frame, zone)
        if (!inFace || zone == Zone.DANGER) {
            drawCard(canvas, cell, look.tileRadius * frame.density, if (zone == Zone.DANGER) color else null, frame)
        }
        val pad = min(cell.width, cell.height) * 0.1f
        // Text is sized from this, not from the height alone: a tile taller than it is wide would
        // otherwise get a name too big for its width and a number with no width left at all.
        val base = GaugeCarLayout.textBase(cell.width, cell.height) * textMul(frame)
        val tileStyle = frame.style.tile
        val stripe = if (tileStyle == TileStyle.STRIPE) pad * 0.45f else 0f
        val left = cell.left + pad + if (stripe > 0f) stripe + pad * 0.6f else 0f
        // The small ring stands at the right and the text keeps clear of it.
        val ring = if (tileStyle == TileStyle.RING) min(cell.height - pad * 2f, cell.width * 0.34f) else 0f
        val inner = cell.right - pad - left - if (ring > 0f) ring + pad * 0.6f else 0f
        val fraction = reading?.let { GaugeSpec.of(cell.gauge).fraction(it) }

        if (tileStyle == TileStyle.FILL && fraction != null) {
            // The card itself is the bar: clipped, so the filled part keeps the card's own corners.
            canvas.save()
            canvas.clipRect(cell.left, cell.top, cell.left + cell.width * fraction, cell.bottom)
            box.set(cell.left, cell.top, cell.right, cell.bottom)
            fill.color = (color and 0x00FFFFFF) or (FILL_ALPHA shl 24)
            val corner = look.tileRadius * frame.density
            canvas.drawRoundRect(box, corner, corner, fill)
            canvas.restore()
        }
        if (ring > 0f) {
            val width = ring * 0.13f
            val r = (ring - width) / 2f
            val ringX = cell.right - pad - ring / 2f
            val ringY = (cell.top + cell.bottom) / 2f
            box.set(ringX - r, ringY - r, ringX + r, ringY + r)
            stroke.strokeWidth = width
            stroke.color = look.progressTrack
            canvas.drawArc(box, -90f, 360f, false, stroke)
            if (fraction != null) {
                stroke.color = color
                canvas.drawArc(box, -90f, 360f * fraction, false, stroke)
            }
        }
        if (stripe > 0f) {
            box.set(cell.left + pad, cell.top + pad, cell.left + pad + stripe, cell.bottom - pad)
            fill.color = color
            canvas.drawRoundRect(box, stripe, stripe, fill)
        }

        val name = labelOf(cell.gauge)
        label.color = look.textSecondary
        label.textAlign = Paint.Align.LEFT
        val room = min(cell.height, cell.width * 0.6f)
        fit(label, name, inner, readable(base * 0.2f, MIN_NAME_DP * frame.density, room * 0.26f))
        canvas.drawText(name, left, cell.top + pad + label.textSize * 0.85f, label)
        val nameBottom = cell.top + pad + label.textSize * 1.15f

        val shown = if (reading == null) "—" else GaugeFormat.text(cell.gauge, reading, frame.imperial)
        val unit = GaugeFormat.unit(cell.gauge, frame.imperial)
        label.textSize = readable(base * 0.14f, MIN_UNIT_DP * frame.density, room * 0.22f)
        val unitWidth = label.measureText(unit)
        val lean = if (tileStyle == TileStyle.SPORT) base * 0.46f * DIGIT_HEIGHT * SPORT_LEAN else 0f
        fit(value, shown, (inner - unitWidth - pad * 0.4f - lean).coerceAtLeast(base * 0.3f), base * 0.46f)
        // On a filled card the fill carries the state, and the number must stand out from it.
        value.color = when {
            reading == null -> look.textTertiary
            tileStyle == TileStyle.FILL -> look.textPrimary
            else -> color
        }
        value.textAlign = Paint.Align.LEFT
        val baseline = cell.bottom - pad - base * when (tileStyle) {
            TileStyle.BAR -> 0.12f
            TileStyle.SEGMENTS -> 0.16f
            TileStyle.SPORT -> 0.2f
            else -> 0.05f
        }
        // Large text: the number gives way before it runs up into the name.
        value.textSize = min(value.textSize, ((baseline - nameBottom) / DIGIT_HEIGHT).coerceAtLeast(1f))
        if (lean > 0f) value.textSkewX = -SPORT_LEAN
        canvas.drawText(shown, left, baseline, value)
        canvas.drawText(unit, left + value.measureText(shown) + pad * 0.4f + lean * 0.5f, baseline, label)
        value.textSkewX = 0f

        if (tileStyle == TileStyle.SPORT) {
            val height = GaugeCarLayout.textBase(cell.width, cell.height) * 0.13f
            val barBottom = cell.bottom - pad * 0.6f
            drawRamp(canvas, left, left + inner, barBottom - height, barBottom, TILE_SEGMENTS, 1f, GaugeSpec.of(cell.gauge), reading, frame)
        }
        if (tileStyle == TileStyle.SEGMENTS) drawTileSegments(canvas, cell, left, inner, pad, fraction, color, look)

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

    /** The bottom bar as separate blocks. */
    private fun drawTileSegments(canvas: Canvas, cell: GaugeCell, left: Float, inner: Float, pad: Float, fraction: Float?, color: Int, look: HomeDashboardLook) {
        val height = GaugeCarLayout.textBase(cell.width, cell.height) * 0.085f
        val top = cell.bottom - pad * 0.55f - height
        val step = inner / TILE_SEGMENTS
        drawSegments(TILE_SEGMENTS, fraction, look.progressTrack, color) { i, paint ->
            box.set(left + step * i, top, left + step * (i + 1f - SEGMENT_GAP), top + height)
            fill.color = paint
            canvas.drawRoundRect(box, height * 0.2f, height * 0.2f, fill)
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

    /** [preferred], but on a short card no smaller than [least], as long as that stays within [room]. */
    private fun readable(preferred: Float, least: Float, room: Float): Float = max(preferred, min(least, room))

    /** Sets [paint]'s size to [preferred], shrunk until [text] fits in [maxWidth]. */
    private fun fit(paint: Paint, text: String, maxWidth: Float, preferred: Float) {
        paint.textSize = preferred
        val measured = paint.measureText(text)
        if (measured > maxWidth && measured > 0f) paint.textSize = preferred * maxWidth / measured
    }

    private companion object {
        /** Divisions of a dial's scale when the preset marks them. */
        const val TICKS = 10

        /** Blocks around an open arc, up a column, and along a tile. */
        const val SEGMENTS = 27
        const val COLUMN_STEPS = 14
        const val TILE_SEGMENTS = 14

        /** The race dash: blocks in its bar, how far everything leans, and its unlit warning blocks. */
        const val RAMP_SEGMENTS = 24

        /** A dash is one large face: more blocks in its scale, and the margin its card keeps around the cells. */
        const val DASH_SEGMENTS = 40
        const val DASH_INSET_DP = 10f
        const val SPORT_LEAN = 0.2f
        const val RAMP_WARNING_ALPHA = 0x59

        /** The gap between two blocks, as a share of one block's place. */
        const val SEGMENT_GAP = 0.22f

        /** How finely the danger range is marked on a printed scale. */
        const val BAND_STEPS = 90

        /** How strongly a filled card shows its level: enough to see, faint enough to read over. */
        const val FILL_ALPHA = 0x40

        /** How tall the digits stand, as a share of their text size. */
        const val DIGIT_HEIGHT = 0.74f
        /** The smallest a gauge's name and unit may be drawn: sized from the card alone they came out near 10dp at 800x480. */
        const val MIN_NAME_DP = 16f
        const val MIN_UNIT_DP = 14f
        const val NOTICE_DP = 48f
        const val NOTICE_GAP_DP = 10f
    }
}
