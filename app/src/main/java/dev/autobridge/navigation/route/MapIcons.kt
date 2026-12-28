package dev.autobridge.navigation.route

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import dev.autobridge.car.HomeDashboardTheme
import dev.autobridge.design.ThemePalette

/** The pictures [MapStyle] names but cannot carry: the vehicle's arrow and the places. Drawn in the theme's colours. */
internal object MapIcons {
    /** [density] is the drawing surface's, which is not always the phone's. */
    fun pictures(colors: ThemePalette, density: Float, arrowDp: Int): Map<String, Bitmap> =
        MapPlace.entries.associate { MapStyle.PLACE_PREFIX + it.subclass to place(it, colors, density) } +
            (MapStyle.ARROW to arrow(colors, density, arrowDp))

    private fun blank(dp: Int, density: Float): Bitmap {
        val size = (dp * density).toInt().coerceAtLeast(1)
        // Its own density, or the map would scale it by the phone's.
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply { this.density = (density * 160).toInt() }
    }

    private fun arrow(colors: ThemePalette, density: Float, dp: Int): Bitmap {
        val out = blank(dp, density)
        val s = out.width.toFloat()
        val path = Path().apply {
            moveTo(s * 0.5f, s * 0.06f)
            lineTo(s * 0.88f, s * 0.92f)
            lineTo(s * 0.5f, s * 0.72f)
            lineTo(s * 0.12f, s * 0.92f)
            close()
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colors.accent }
        Canvas(out).apply {
            drawPath(path, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeJoin = Paint.Join.ROUND
            paint.strokeWidth = s * 0.08f
            paint.color = 0xFFFFFFFF.toInt()
            drawPath(path, paint)
        }
        return out
    }

    private fun place(place: MapPlace, colors: ThemePalette, density: Float): Bitmap {
        val out = blank(26, density)
        val s = out.width.toFloat()
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = when (place) {
            MapPlace.FUEL -> HomeDashboardTheme.mix(colors.accent, colors.danger, 0.55f)
            MapPlace.CHARGING -> colors.good
            else -> colors.accent
        }
        canvas.drawRoundRect(RectF(s * 0.04f, s * 0.04f, s * 0.96f, s * 0.96f), s * 0.24f, s * 0.24f, paint)
        paint.color = colors.background
        when (place) {
            MapPlace.FUEL -> {
                canvas.drawRoundRect(RectF(s * 0.28f, s * 0.24f, s * 0.56f, s * 0.76f), s * 0.05f, s * 0.05f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = s * 0.07f
                canvas.drawPath(Path().apply {
                    moveTo(s * 0.56f, s * 0.52f); lineTo(s * 0.65f, s * 0.52f); lineTo(s * 0.65f, s * 0.68f)
                    lineTo(s * 0.74f, s * 0.68f); lineTo(s * 0.74f, s * 0.38f); lineTo(s * 0.65f, s * 0.28f)
                }, paint)
            }
            MapPlace.CHARGING -> canvas.drawPath(Path().apply {
                moveTo(s * 0.56f, s * 0.18f); lineTo(s * 0.30f, s * 0.54f); lineTo(s * 0.47f, s * 0.54f)
                lineTo(s * 0.42f, s * 0.82f); lineTo(s * 0.70f, s * 0.44f); lineTo(s * 0.52f, s * 0.44f); close()
            }, paint)
            MapPlace.PARKING, MapPlace.TOILETS -> {
                val letters = if (place == MapPlace.PARKING) "P" else "WC"
                paint.typeface = android.graphics.Typeface.DEFAULT_BOLD
                paint.textAlign = Paint.Align.CENTER
                paint.textSize = s * if (letters.length == 1) 0.68f else 0.46f
                canvas.drawText(letters, s / 2, s / 2 - (paint.ascent() + paint.descent()) / 2, paint)
            }
        }
        return out
    }
}
