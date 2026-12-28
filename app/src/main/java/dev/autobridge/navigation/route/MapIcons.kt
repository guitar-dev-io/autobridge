package dev.autobridge.navigation.route

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import dev.autobridge.car.HomeDashboardTheme
import dev.autobridge.design.ThemePalette

/** The pictures [MapStyle] names but cannot carry: the vehicle's arrow and the places. Drawn in the theme's colours. */
internal object MapIcons {
    /** From a pin's point up to the middle of its head. */
    const val PIN_HEAD_DP = 28f
    private const val PIN_WIDTH_DP = 38
    private const val PIN_HEIGHT_DP = 46
    private const val WHITE = Color.WHITE

    /** How much larger pins and places are on a car's screen, which is read from further away. */
    const val CAR_SCALE = 1.4f

    /** [density] is the drawing surface's, which is not always the phone's. */
    fun pictures(
        colors: ThemePalette, density: Float, arrowDp: Int, marker: VehicleMarker = RouteSettings.current().marker, scale: Float = 1f
    ): Map<String, Bitmap> =
        (MapPlace.entries.associate { MapStyle.PLACE_PREFIX + it.subclass to place(it, colors, density * scale) } +
            listOf("destination", "stop", "start", "result").associate { MapStyle.PIN_PREFIX + it to pin(it, colors, density * scale) })
            // Drawn finer for the scale, but still for this surface, or the map would shrink them back.
            .onEach { it.value.density = (density * 160).toInt() } +
            (MapStyle.ARROW to vehicle(marker, colors, density, arrowDp))

    private fun blank(dp: Int, density: Float): Bitmap {
        val size = (dp * density).toInt().coerceAtLeast(1)
        // Its own density, or the map would scale it by the phone's.
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply { this.density = (density * 160).toInt() }
    }

    private fun vehicle(marker: VehicleMarker, colors: ThemePalette, density: Float, arrowDp: Int): Bitmap {
        // A car seen from above needs more room than an arrow to be told from another.
        val size = ((arrowDp + if (marker == VehicleMarker.ARROW) 0 else 24) * density).toInt().coerceAtLeast(1)
        return VehicleMarkerIcon.draw(marker, size, colors).apply { this.density = (density * 160).toInt() }
    }

    /** A drop standing on its point, or for the start a ring round it. */
    private fun pin(kind: String, colors: ThemePalette, density: Float): Bitmap {
        val ring = kind == "start"
        val out = Bitmap.createBitmap(
            ((if (ring) 26 else PIN_WIDTH_DP) * density).toInt().coerceAtLeast(1), ((if (ring) 26 else PIN_HEIGHT_DP) * density).toInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888
        ).apply { this.density = (density * 160).toInt() }
        val canvas = Canvas(out)
        canvas.scale(density, density)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        if (ring) {
            shadow(canvas, paint) { canvas.drawCircle(13f, 13.8f, 9.5f, paint) }
            paint.color = WHITE
            canvas.drawCircle(13f, 13f, 10f, paint)
            paint.color = colors.accent
            canvas.drawCircle(13f, 13f, 5.5f, paint)
            return out
        }
        val color = if (kind == "stop") STOP else GOAL
        val x = PIN_WIDTH_DP / 2f
        val y = PIN_HEIGHT_DP - PIN_HEAD_DP
        fun drop(r: Float, tip: Float) = Path().apply {
            // Round over the top, then drawn in to the point.
            arcTo(RectF(x - r, y - r, x + r, y + r), 155f, 230f, true)
            quadTo(x + r * 0.45f, y + r * 1.15f, x, tip)
            quadTo(x - r * 0.45f, y + r * 1.15f, x - r * 0.906f, y + r * 0.423f)
            close()
        }
        // Where it touches the ground.
        paint.color = 0x50000000
        paint.maskFilter = BlurMaskFilter(1.5f, BlurMaskFilter.Blur.NORMAL)
        canvas.drawOval(RectF(x - 6f, PIN_HEIGHT_DP - 4.5f, x + 6f, PIN_HEIGHT_DP - 0.5f), paint)
        paint.maskFilter = null
        val tip = PIN_HEIGHT_DP - 2f
        shadow(canvas, paint) { canvas.drawPath(drop(15.5f, tip), paint) }
        paint.color = WHITE
        canvas.drawPath(drop(15.5f, tip), paint)
        paint.shader = LinearGradient(0f, y - 14f, 0f, tip, HomeDashboardTheme.mix(color, WHITE, 0.16f), HomeDashboardTheme.mix(color, Color.BLACK, 0.16f), Shader.TileMode.CLAMP)
        canvas.drawPath(drop(13.5f, tip - 3.5f), paint)
        paint.shader = null
        paint.color = WHITE
        // The plain map pin everybody knows; a search result carries its number there instead.
        if (kind != "result") canvas.drawCircle(x, y, 5f, paint)
        return out
    }

    private inline fun shadow(canvas: Canvas, paint: Paint, draw: () -> Unit) {
        paint.color = 0x55000000
        paint.maskFilter = BlurMaskFilter(2f, BlurMaskFilter.Blur.NORMAL)
        canvas.save()
        canvas.translate(0f, 0.8f)
        draw()
        canvas.restore()
        paint.maskFilter = null
    }

    /** A round badge in the colour of its kind, whatever the theme: the same on every map. */
    private fun place(place: MapPlace, colors: ThemePalette, density: Float): Bitmap {
        val out = blank(28, density)
        val s = out.width.toFloat()
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        canvas.save()
        canvas.scale(density, density)
        shadow(canvas, paint) { canvas.drawCircle(14f, 14f, 11.5f, paint) }
        canvas.restore()
        paint.color = if (colors.isLight) WHITE else colors.background
        canvas.drawCircle(s / 2, s / 2, s * 0.43f, paint)
        val color = when (place) {
            MapPlace.FUEL -> 0xFFE0660B.toInt()
            MapPlace.CHARGING -> 0xFF1E8E3E.toInt()
            MapPlace.PARKING -> 0xFF2A6FDB.toInt()
            MapPlace.TOILETS -> 0xFF7A55C7.toInt()
        }
        paint.color = color
        canvas.drawCircle(s / 2, s / 2, s * 0.375f, paint)
        paint.color = WHITE
        // The signs are drawn on the whole square, and shrunk into the disc.
        canvas.scale(0.66f, 0.66f, s / 2, s / 2)
        when (place) {
            MapPlace.FUEL -> {
                canvas.drawRoundRect(RectF(s * 0.24f, s * 0.2f, s * 0.56f, s * 0.8f), s * 0.05f, s * 0.05f, paint)
                paint.color = color
                canvas.drawRect(s * 0.31f, s * 0.28f, s * 0.49f, s * 0.43f, paint)
                paint.color = WHITE
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = s * 0.07f
                canvas.drawPath(Path().apply {
                    moveTo(s * 0.56f, s * 0.52f); lineTo(s * 0.65f, s * 0.52f); lineTo(s * 0.65f, s * 0.7f)
                    lineTo(s * 0.76f, s * 0.7f); lineTo(s * 0.76f, s * 0.38f); lineTo(s * 0.66f, s * 0.27f)
                }, paint)
            }
            MapPlace.CHARGING -> canvas.drawPath(Path().apply {
                moveTo(s * 0.58f, s * 0.12f); lineTo(s * 0.26f, s * 0.55f); lineTo(s * 0.46f, s * 0.55f)
                lineTo(s * 0.4f, s * 0.88f); lineTo(s * 0.74f, s * 0.43f); lineTo(s * 0.53f, s * 0.43f); close()
            }, paint)
            MapPlace.PARKING -> {
                paint.typeface = Typeface.DEFAULT_BOLD
                paint.textAlign = Paint.Align.CENTER
                paint.textSize = s * 0.8f
                canvas.drawText("P", s * 0.51f, s / 2 - (paint.ascent() + paint.descent()) / 2, paint)
            }
            // Two people side by side, as on the door.
            MapPlace.TOILETS -> {
                for (x in floatArrayOf(0.3f, 0.7f)) canvas.drawCircle(s * x, s * 0.22f, s * 0.085f, paint)
                canvas.drawRoundRect(RectF(s * 0.18f, s * 0.34f, s * 0.42f, s * 0.6f), s * 0.05f, s * 0.05f, paint)
                canvas.drawRect(s * 0.22f, s * 0.55f, s * 0.29f, s * 0.86f, paint)
                canvas.drawRect(s * 0.31f, s * 0.55f, s * 0.38f, s * 0.86f, paint)
                canvas.drawPath(Path().apply {
                    moveTo(s * 0.63f, s * 0.34f); lineTo(s * 0.77f, s * 0.34f); lineTo(s * 0.87f, s * 0.67f); lineTo(s * 0.53f, s * 0.67f); close()
                }, paint)
                canvas.drawRect(s * 0.62f, s * 0.6f, s * 0.69f, s * 0.86f, paint)
                canvas.drawRect(s * 0.71f, s * 0.6f, s * 0.78f, s * 0.86f, paint)
            }
        }
        return out
    }

    private val GOAL = 0xFFE23B32.toInt()
    private val STOP = 0xFFEE8A00.toInt()
}
