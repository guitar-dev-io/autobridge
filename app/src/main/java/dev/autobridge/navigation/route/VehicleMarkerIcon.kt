package dev.autobridge.navigation.route

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import dev.autobridge.design.ThemePalette

enum class VehicleMarker { ARROW, SEDAN, SUV, PICKUP, EV }

/** The vehicle on the map, seen from above and pointing up, in the theme's accent. */
internal object VehicleMarkerIcon {
    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val GLASS = 0xFF26323C.toInt()

    fun draw(kind: VehicleMarker, size: Int, palette: ThemePalette): Bitmap {
        val picture = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(picture)
        // Everything below is drawn on a square of 100 units.
        canvas.scale(size / 100f, size / 100f)
        if (kind == VehicleMarker.ARROW) arrow(canvas, palette) else car(canvas, kind, palette)
        return picture
    }

    private fun arrow(canvas: Canvas, palette: ThemePalette) {
        val path = Path().apply {
            moveTo(50f, 6f)
            lineTo(88f, 92f)
            lineTo(50f, 72f)
            lineTo(12f, 92f)
            close()
        }
        outlined(canvas, path, palette.accent, 8f)
    }

    private fun car(canvas: Canvas, kind: VehicleMarker, palette: ThemePalette) {
        val wide = if (kind == VehicleMarker.SUV || kind == VehicleMarker.PICKUP) 23f else 20f
        val nose = if (kind == VehicleMarker.PICKUP) 11f else 16f
        val body = Path().apply {
            addRoundRect(RectF(50 - wide, 5f, 50 + wide, 95f), floatArrayOf(nose, nose, nose, nose, 9f, 9f, 9f, 9f), Path.Direction.CW)
        }
        // Mirrors, under the body.
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.accent }
        canvas.drawRoundRect(RectF(50 - wide - 6, 33f, 50 + wide + 6, 39f), 3f, 3f, paint)
        outlined(canvas, body, palette.accent, 5f)

        paint.color = GLASS
        val inset = 5f
        fun glass(top: Float, bottom: Float, narrowTop: Float, narrowBottom: Float) = canvas.drawPath(Path().apply {
            moveTo(50 - wide + inset + narrowTop, top)
            lineTo(50 + wide - inset - narrowTop, top)
            lineTo(50 + wide - inset - narrowBottom, bottom)
            lineTo(50 - wide + inset + narrowBottom, bottom)
            close()
        }, paint)
        glass(29f, 41f, 0f, 3f)
        when (kind) {
            VehicleMarker.PICKUP -> {
                glass(54f, 58f, 2f, 2f)
                // The open bed.
                paint.color = MapStyle.mix(palette.accent, 0xFF000000.toInt(), 0.35f)
                canvas.drawRoundRect(RectF(50 - wide + 5, 62f, 50 + wide - 5, 90f), 3f, 3f, paint)
            }
            VehicleMarker.SUV -> {
                glass(82f, 89f, 2f, 0f)
                paint.color = WHITE
                paint.strokeWidth = 2.5f
                canvas.drawLine(50 - wide + 6, 46f, 50 - wide + 6, 78f, paint)
                canvas.drawLine(50 + wide - 6, 46f, 50 + wide - 6, 78f, paint)
            }
            else -> glass(70f, 80f, 3f, 0f)
        }
        if (kind == VehicleMarker.EV) {
            paint.color = WHITE
            canvas.drawPath(Path().apply {
                moveTo(53f, 43f)
                lineTo(42f, 58f)
                lineTo(49f, 58f)
                lineTo(47f, 69f)
                lineTo(58f, 53f)
                lineTo(51f, 53f)
                close()
            }, paint)
        }
    }

    private fun outlined(canvas: Canvas, path: Path, color: Int, width: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeWidth = width
        paint.color = WHITE
        canvas.drawPath(path, paint)
    }
}
