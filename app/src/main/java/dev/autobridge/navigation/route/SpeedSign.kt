package dev.autobridge.navigation.route

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.design.ThemePalette

/** The round speed limit sign, red-edged as on the road; filled red while the car is over it. */
internal object SpeedSign {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun draw(canvas: Canvas, x: Float, y: Float, radius: Float, kmh: Int, over: Boolean, palette: ThemePalette, face: Typeface) {
        // White in every theme, as the signs outside are.
        paint.color = if (over) palette.danger else WHITE
        canvas.drawCircle(x, y, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = radius * 0.2f
        paint.color = if (over) WHITE else palette.danger
        canvas.drawCircle(x, y, radius * 0.88f, paint)
        paint.style = Paint.Style.FILL
        paint.typeface = face
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = radius * if (kmh >= 100) 0.72f else 0.9f
        paint.color = if (over) WHITE else BLACK
        canvas.drawText(kmh.toString(), x, y - (paint.ascent() + paint.descent()) / 2, paint)
    }

    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val BLACK = 0xFF101010.toInt()
}

/** The same sign as a view, for the phone's map. */
@SuppressLint("ViewConstructor")
internal class SpeedSignView(context: Context) : View(context) {
    private var limit = 0
    private var over = false

    fun bind(kmh: Int?, speedKmh: Float) {
        visibility = if (kmh == null) GONE else VISIBLE
        val above = kmh != null && speedKmh > kmh + 4
        if (kmh == null || kmh == limit && above == over) return
        limit = kmh
        over = above
        contentDescription = context.getString(dev.autobridge.R.string.route_limit_is, kmh)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val radius = minOf(width, height) / 2f
        SpeedSign.draw(canvas, width / 2f, height / 2f, radius, limit, over, HomeDashboardLook.current().palette,
            dev.autobridge.ui.AppFonts.bold() ?: Typeface.DEFAULT_BOLD)
    }
}
