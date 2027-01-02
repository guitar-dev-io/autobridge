package dev.autobridge.navigation.route

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.navigation.NavRect
import dev.autobridge.navigation.NavSettings
import dev.autobridge.navigation.NavStatus
import dev.autobridge.navigation.NavVariant
import dev.autobridge.navigation.NavWidgetRenderer
import dev.autobridge.navigation.Navigation
import dev.autobridge.navigation.NavigationWidget
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp

/**
 * The phone's compact turn card: arrow, distance, what to do and on which road. Ordinary text views,
 * so a long road name wraps or ends in an ellipsis instead of being cut. [small] is the
 * picture-in-picture strip, with the arrow and distance alone.
 */
@SuppressLint("ViewConstructor")
internal class TurnCard(context: Context, private val small: Boolean = false) : LinearLayout(context) {
    private val renderer = NavWidgetRenderer(context)
    private val arrow = object : View(context) {
        override fun onDraw(canvas: Canvas) {
            val info = Navigation.state.value.info ?: return
            renderer.drawArrow(canvas, RectF(0f, 0f, width.toFloat(), height.toFloat()), info,
                NavigationWidget.theme(HomeDashboardLook.current()))
        }
    }
    private val distance = text(if (small) 18f else 32f, bold = true)
    private val action = text(if (small) 13f else 18f, bold = true)
    // A sign's places are not to be cut.
    private val road = text(14f, muted = true).apply { maxLines = 4 }
    private val after = text(13f, muted = true)
    private val lanes = object : View(context) {
        override fun onDraw(canvas: Canvas) {
            val shown = Navigation.state.value.info?.lanes ?: return
            renderer.drawLanes(canvas, RectF(0f, 0f, width.toFloat(), height.toFloat()), shown,
                NavigationWidget.theme(HomeDashboardLook.current()), resources.displayMetrics.density)
        }
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val pad = context.dp(if (small) 4 else 12)
        setPadding(pad, pad, context.dp(if (small) 6 else 16), pad)
        background = AutoBridgeDesign.surface(context, AutoBridgeDesign.SURFACE, if (small) 0 else 24,
            exact = small)
        val side = context.dp(if (small) 26 else 64)
        addView(arrow, LayoutParams(side, side).apply { marginEnd = context.dp(if (small) 6 else 14) })
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            // As wide as their text: a TextView as wide as its parent is not measured again when its
            // text grows, and "2.5 km" was cut to the width of the "90 m" before it.
            fun line(view: View) = addView(view, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            line(distance)
            if (!small) {
                line(action)
                line(road)
                addView(lanes, LayoutParams(LayoutParams.MATCH_PARENT, context.dp(38)).apply { topMargin = context.dp(6) })
                line(after)
            }
        })
    }

    /** Fills the card from the shared guidance; [verb] is the instruction without the road's name. */
    fun bind(verb: String?, texts: NavTexts, then: String? = null) {
        after.text = then.orEmpty()
        val state = Navigation.state.value
        val choose = !state.info?.lanes.isNullOrEmpty()
        lanes.visibility = if (choose) View.VISIBLE else View.GONE
        lanes.invalidate()
        // One thing at a time: the lane first, the turn after this one later.
        after.visibility = if (then == null || choose) View.GONE else View.VISIBLE
        val info = state.info
        arrow.visibility = if (info?.maneuver != null || info?.icon != null) View.VISIBLE else View.GONE
        arrow.invalidate()
        val meters = info?.nextDistance
        distance.text = meters?.text ?: info?.nextDistance?.meters?.let(texts::distance).orEmpty()
        distance.visibility = if (distance.text.isEmpty()) View.GONE else View.VISIBLE
        action.text = when {
            state.status == NavStatus.ARRIVED -> context.getString(dev.autobridge.R.string.route_turn_arrive)
            state.status == NavStatus.REROUTING -> context.getString(dev.autobridge.R.string.route_rerouting)
            info == null -> context.getString(dev.autobridge.R.string.route_waiting_gps)
            else -> info.exitLabel ?: verb ?: info.instruction.orEmpty()
        }
        road.text = info?.roadName.orEmpty()
        road.visibility = if (road.text.isEmpty() || road.text == action.text) View.GONE else View.VISIBLE
    }

    private fun text(size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(context).apply {
        textSize = size
        setTextColor(if (muted) AutoBridgeDesign.TEXT_MUTED else AutoBridgeDesign.TEXT)
        if (bold) typeface = dev.autobridge.ui.AppFonts.bold()
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        setPadding(0, context.dp(2), 0, context.dp(2))
    }
}

/** The glyphs of the three round buttons, drawn so they take the theme's colours. */
@SuppressLint("ViewConstructor")
internal class MapGlyph(context: Context, private val kind: Kind) : View(context) {
    enum class Kind { LOCATE, COMPASS, LAYERS, OVERVIEW, PIP, SEARCH }

    /** The map's bearing, which the compass needle turns against. */
    var bearing = 0f
        set(value) { if (field != value) { field = value; invalidate() } }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val x = width / 2f
        val y = height / 2f
        val r = minOf(width, height) * 0.22f
        paint.color = AutoBridgeDesign.TEXT
        paint.strokeWidth = r * 0.2f
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.style = Paint.Style.STROKE
        when (kind) {
            Kind.LOCATE -> {
                canvas.drawCircle(x, y, r * 0.8f, paint)
                for ((dx, dy) in listOf(0 to -1, 0 to 1, -1 to 0, 1 to 0)) {
                    canvas.drawLine(x + dx * r * 0.8f, y + dy * r * 0.8f, x + dx * r * 1.25f, y + dy * r * 1.25f, paint)
                }
                paint.style = Paint.Style.FILL
                canvas.drawCircle(x, y, r * 0.3f, paint)
            }
            Kind.COMPASS -> {
                canvas.save()
                canvas.rotate(-bearing, x, y)
                paint.style = Paint.Style.FILL
                fun needle(tip: Float, color: Int) {
                    paint.color = color
                    canvas.drawPath(Path().apply {
                        moveTo(x, y + tip)
                        lineTo(x - r * 0.42f, y)
                        lineTo(x + r * 0.42f, y)
                        close()
                    }, paint)
                }
                needle(-r * 1.3f, AutoBridgeDesign.DANGER)
                needle(r * 1.3f, AutoBridgeDesign.TEXT)
                canvas.restore()
            }
            // The whole way: two ends and the road between them.
            Kind.OVERVIEW -> {
                canvas.drawPath(Path().apply {
                    moveTo(x - r * 0.8f, y + r * 0.8f)
                    cubicTo(x + r * 0.9f, y + r * 0.5f, x - r * 0.9f, y - r * 0.5f, x + r * 0.8f, y - r * 0.8f)
                }, paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(x - r * 0.8f, y + r * 0.8f, r * 0.3f, paint)
                canvas.drawCircle(x + r * 0.8f, y - r * 0.8f, r * 0.3f, paint)
            }
            Kind.SEARCH -> {
                canvas.drawCircle(x - r * 0.2f, y - r * 0.2f, r * 0.75f, paint)
                canvas.drawLine(x + r * 0.35f, y + r * 0.35f, x + r, y + r, paint)
            }
            Kind.PIP -> {
                canvas.drawRoundRect(x - r * 1.15f, y - r * 0.85f, x + r * 1.15f, y + r * 0.85f, r * 0.2f, r * 0.2f, paint)
                paint.style = Paint.Style.FILL
                canvas.drawRect(x, y, x + r * 0.85f, y + r * 0.55f, paint)
            }
            Kind.LAYERS -> {
                fun sheet(top: Float) = Path().apply {
                    moveTo(x, top - r * 0.55f)
                    lineTo(x + r * 1.15f, top)
                    lineTo(x, top + r * 0.55f)
                    lineTo(x - r * 1.15f, top)
                    close()
                }
                canvas.drawPath(sheet(y - r * 0.35f), paint)
                canvas.drawPath(Path().apply {
                    moveTo(x - r * 1.15f, y + r * 0.35f)
                    lineTo(x, y + r * 0.9f)
                    lineTo(x + r * 1.15f, y + r * 0.35f)
                }, paint)
            }
        }
    }
}
