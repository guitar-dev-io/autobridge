package dev.autobridge.navigation.route

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.edit
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.diagnostics.FeatureGuard
import dev.autobridge.navigation.NavigationWidget

/**
 * The floating map's picture and buttons, painted the same on the car's canvas and in the phone's
 * view. The map itself is [MapPanelFeed]'s snapshot, so there is no second map engine or session.
 */
class FloatingMap(context: Context, private val surface: String, private val onChanged: () -> Unit) {
    enum class Hit { OPEN, CLOSE, FOLD, SIZE, MOVE, NONE }

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("autobridge_route", Context.MODE_PRIVATE)
    private val texts = NativeTexts(app)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val picture = Paint(Paint.FILTER_BITMAP_FLAG)

    var state = FloatingState.decode(prefs.getString(key(), null))
        set(value) {
            field = value
            prefs.edit { putString(key(), value.encode()) }
            onChanged()
        }

    /** Closed for this trip only; the next one shows it again. */
    private var closed = false
    private var grown = false
    var box: FloatingWindow.Box? = null
        private set
    private var buttons = emptyList<Pair<Hit, RectF>>()

    private companion object {
        const val LEAST_DP = 180
        const val GROW_M = 250.0
    }

    private fun key() = "floating_$surface"

    /** Whether there is a trip to show; also forgets a close once the trip is over. */
    fun wanted(): Boolean {
        val phase = NativeNavigation.session.state.value.phase
        if (phase == SessionPhase.IDLE) closed = false
        val config = RouteSettings.current()
        return !closed && config.mapEnabled && config.floatingMap && phase == SessionPhase.ACTIVE &&
            FeatureGuard.on(FeatureGuard.Feature.FLOATING)
    }

    /** Draws inside [area]; [at] overrides the stored corner while a finger is dragging. */
    fun draw(canvas: Canvas, area: Rect, density: Float, feed: ((Int, Int) -> Bitmap?)?, at: FloatingWindow.Box? = null) {
        // In a space this small it would cover all there is, as when the car keeps most of the screen for itself.
        if (!wanted() || area.height() < LEAST_DP * density || area.width() < LEAST_DP * density) {
            box = null
            feed?.invoke(0, 0)
            return
        }
        val progress = NativeNavigation.session.state.value.progress
        val next = progress?.next
        // Grown while a turn is near; what the user chose is kept and comes back after it.
        val near = progress != null && !progress.offRoute && progress.distanceToNextM < if (grown) GROW_M + 50 else GROW_M
        grown = near && RouteSettings.current().floatingGrows && !state.minimized
        val placed = at ?: FloatingWindow.place(
            FloatingWindow.Box(area.left, area.top, area.width(), area.height()), if (grown) state.copy(large = true) else state,
            (10 * density).toInt(), (64 * density).toInt()
        )
        box = placed
        val look = HomeDashboardLook.current()
        val palette = look.palette
        val rect = RectF(placed.left.toFloat(), placed.top.toFloat(), placed.right.toFloat(), placed.bottom.toFloat())
        val radius = palette.corners.card * density
        val line = if (progress != null && next != null)
            "${texts.distance(NavigationSession.rounded(progress.distanceToNextM))} · ${texts.instruction(next.copy(exitSign = null))}"
        else app.getString(dev.autobridge.R.string.route_running)

        canvas.save()
        canvas.clipPath(Path().apply { addRoundRect(rect, radius, radius, Path.Direction.CW) })
        fill.color = palette.surface
        canvas.drawRect(rect, fill)
        if (!state.minimized) {
            feed?.invoke(placed.width, placed.height)?.let { canvas.drawBitmap(it, null, rect, picture) }
            val strip = 30 * density
            fill.color = palette.surface
            canvas.drawRect(rect.left, rect.bottom - strip, rect.right, rect.bottom, fill)
            text.typeface = NavigationWidget.theme(look).regular
            text.textSize = 14 * density * look.textScale.coerceIn(0.9f, 1.2f)
            text.color = palette.text
            // The arrival time at the end, where the strip has room for both.
            val arrival = progress?.let { app.getString(dev.autobridge.R.string.route_arrive_at, texts.arrivalTime(it.remainingSec)) }
                ?.takeIf { text.measureText(it) < rect.width() * 0.4f }
            var space = rect.width() - 16 * density
            if (arrival != null) {
                text.color = palette.textSecondary
                val wide = text.measureText(arrival)
                canvas.drawText(arrival, rect.right - 8 * density - wide, rect.bottom - strip / 2 - (text.ascent() + text.descent()) / 2, text)
                text.color = palette.text
                space -= wide + 8 * density
            }
            val shown = TextUtils.ellipsize(line, text, space, TextUtils.TruncateAt.END).toString()
            canvas.drawText(shown, rect.left + 8 * density, rect.bottom - strip / 2 - (text.ascent() + text.descent()) / 2, text)
            // Required by the map data licences.
            text.textSize = 8 * density
            text.color = palette.textSecondary
            val room = rect.width() - 16 * density
            text.textSize *= minOf(1f, room / text.measureText(MapStyle.ATTRIBUTION))
            canvas.drawText(MapStyle.ATTRIBUTION, rect.left + 8 * density, rect.bottom - strip - 4 * density, text)
        } else {
            feed?.invoke(0, 0)
        }
        canvas.restore()
        stroke.color = palette.accent
        stroke.strokeWidth = 2 * density
        canvas.drawRoundRect(rect, radius, radius, stroke)

        buttons = if (state.minimized) {
            glyph(canvas, Hit.FOLD, rect, density)
            listOf(Hit.FOLD to rect)
        } else {
            // Each at least 40 dp across, or a quarter of the window when that is smaller.
            val side = minOf(40 * density, rect.width() / 4)
            listOf(Hit.CLOSE, Hit.FOLD, Hit.SIZE, Hit.MOVE).mapIndexed { index, hit ->
                val button = RectF(rect.right - side * (index + 1), rect.top, rect.right - side * index, rect.top + side)
                fill.color = palette.surface
                canvas.drawCircle(button.centerX(), button.centerY(), side * 0.42f, fill)
                glyph(canvas, hit, button, density)
                hit to button
            }
        }
    }

    private fun glyph(canvas: Canvas, hit: Hit, at: RectF, d: Float) {
        stroke.color = HomeDashboardLook.current().palette.text
        stroke.strokeWidth = 2 * d
        val x = at.centerX()
        val y = at.centerY()
        val r = minOf(at.width(), at.height()) * 0.16f
        when {
            hit == Hit.CLOSE -> {
                canvas.drawLine(x - r, y - r, x + r, y + r, stroke)
                canvas.drawLine(x - r, y + r, x + r, y - r, stroke)
            }
            hit == Hit.FOLD && state.minimized -> {
                canvas.drawRect(x - r, y - r, x + r, y + r, stroke)
                canvas.drawCircle(x, y, r * 0.3f, stroke)
            }
            hit == Hit.FOLD -> canvas.drawLine(x - r, y, x + r, y, stroke)
            hit == Hit.SIZE -> {
                canvas.drawLine(x - r, y + r, x + r, y - r, stroke)
                canvas.drawLine(x + r, y - r, x, y - r, stroke)
                canvas.drawLine(x + r, y - r, x + r, y, stroke)
                canvas.drawLine(x - r, y + r, x, y + r, stroke)
                canvas.drawLine(x - r, y + r, x - r, y, stroke)
            }
            else -> {
                canvas.drawLine(x - r, y, x + r, y, stroke)
                canvas.drawLine(x, y - r, x, y + r, stroke)
            }
        }
    }

    /** Not on screen now, so it takes no taps. */
    fun hide() {
        box = null
    }

    fun hit(x: Float, y: Float): Hit {
        if (box?.contains(x, y) != true) return Hit.NONE
        return buttons.firstOrNull { it.second.contains(x, y) }?.first ?: Hit.OPEN
    }

    /** Everything but [Hit.OPEN], which each surface does its own way. */
    fun apply(hit: Hit) {
        when (hit) {
            Hit.CLOSE -> {
                closed = true
                box = null
                onChanged()
            }
            Hit.FOLD -> state = state.copy(minimized = !state.minimized)
            Hit.SIZE -> state = state.copy(large = !state.large)
            Hit.MOVE -> state = state.moved()
            Hit.OPEN, Hit.NONE -> Unit
        }
    }
}
