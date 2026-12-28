package dev.autobridge.navigation.route

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import dev.autobridge.design.ThemePalette

enum class VehicleMarker { ARROW, SEDAN, SUV, PICKUP, EV }

/** The vehicle on the map, seen from above and pointing up: the arrow in the theme's accent, the cars white, since the route under them is the accent. */
internal object VehicleMarkerIcon {
    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val DARK = 0xFF1D262E.toInt()
    private const val SHADE = 0xFFB4C0CB.toInt()
    private const val TAIL = 0xFFE5322D.toInt()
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

    /** What tells one car from another; lengths down the body, on the square of 100. */
    private class Shape(val half: Float, val nose: Float, val tail: Float, val hood: Float, val roof: Float, val roofEnd: Float, val rear: Float)

    private fun car(canvas: Canvas, kind: VehicleMarker, palette: ThemePalette) {
        val shape = when (kind) {
            VehicleMarker.SUV -> Shape(23f, 11f, 8f, 27f, 40f, 78f, 87f)
            VehicleMarker.PICKUP -> Shape(23f, 10f, 5f, 25f, 37f, 51f, 56f)
            VehicleMarker.EV -> Shape(21f, 17f, 15f, 22f, 37f, 70f, 85f)
            else -> Shape(21f, 14f, 12f, 29f, 43f, 66f, 80f)
        }
        val w = shape.half
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun box(left: Float, top: Float, right: Float, bottom: Float, round: Float, color: Int) {
            paint.shader = null
            paint.color = color
            canvas.drawRoundRect(RectF(left, top, right, bottom), round, round, paint)
        }
        val body = body(shape)
        // A soft shadow lifts the car off a map as pale as itself.
        paint.color = 0x70000000
        paint.maskFilter = BlurMaskFilter(5f, BlurMaskFilter.Blur.NORMAL)
        canvas.save()
        canvas.translate(0f, 1.5f)
        canvas.drawPath(body, paint)
        canvas.restore()
        paint.maskFilter = null
        // Tyres and mirrors, showing past the body.
        for (side in floatArrayOf(-1f, 1f)) {
            for (top in floatArrayOf(17f, 68f)) box(50 + side * (w - 1) - 3, top, 50 + side * (w - 1) + 3, top + 14, 2f, DARK)
            box(50 + side * (w + 3) - 4, shape.hood + 5, 50 + side * (w + 3) + 4, shape.hood + 10, 2.5f, SHADE)
        }
        // The body, rounded by its light.
        paint.shader = LinearGradient(50 - w, 0f, 50 + w, 0f, intArrayOf(SHADE, WHITE, WHITE, SHADE), floatArrayOf(0f, 0.28f, 0.72f, 1f), Shader.TileMode.CLAMP)
        canvas.drawPath(body, paint)
        paint.shader = null
        canvas.save()
        canvas.clipPath(body)
        lights(canvas, kind, w)
        canvas.restore()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.2f
        paint.color = DARK
        canvas.drawPath(body, paint)
        // The two folds of the bonnet.
        paint.strokeWidth = 1.2f
        paint.color = 0x50303A44
        canvas.drawLine(50 - w * 0.5f, 13f, 50 - w * 0.62f, shape.hood - 2, paint)
        canvas.drawLine(50 + w * 0.5f, 13f, 50 + w * 0.62f, shape.hood - 2, paint)
        paint.style = Paint.Style.FILL

        cabin(canvas, shape, glassRoof = kind == VehicleMarker.EV)
        when (kind) {
            VehicleMarker.PICKUP -> {
                box(50 - w + 4, 60f, 50 + w - 4, 89f, 2.5f, DARK)
                box(50 - w + 6, 62f, 50 + w - 6, 87f, 1.5f, 0xFF46525D.toInt())
                paint.color = 0xFF2C353E.toInt()
                for (k in -2..2) canvas.drawRect(50 + k * 6f - 0.8f, 62f, 50 + k * 6f + 0.8f, 87f, paint)
            }
            VehicleMarker.SUV -> for (side in floatArrayOf(-1f, 1f))
                box(50 + side * (w - 7.5f) - 1.1f, shape.roof + 2, 50 + side * (w - 7.5f) + 1.1f, shape.roofEnd - 2, 1f, 0xFF76838F.toInt())
            VehicleMarker.EV -> {
                paint.color = palette.good
                canvas.drawPath(Path().apply {
                    moveTo(53f, 40f); lineTo(40f, 57f); lineTo(48.5f, 57f); lineTo(46f, 69f); lineTo(60f, 51f); lineTo(51.5f, 51f); close()
                }, paint)
            }
            else -> Unit
        }
    }

    /** Narrower at both ends than across the doors. */
    private fun body(shape: Shape): Path {
        val w = shape.half
        val front = w - 3f
        val back = w - 2f
        return Path().apply {
            moveTo(50f, 4f)
            cubicTo(50 + front - 6, 4f, 50 + front, 4 + shape.nose * 0.35f, 50 + front + 1, 5 + shape.nose)
            cubicTo(50 + w, 28f, 50 + w, 70f, 50 + back, 95 - shape.tail)
            cubicTo(50 + back - 1, 96f, 50 + back - 6, 96f, 50f, 96f)
            cubicTo(50 - back + 6, 96f, 50 - back + 1, 96f, 50 - back, 95 - shape.tail)
            cubicTo(50 - w, 70f, 50 - w, 28f, 50 - front - 1, 5 + shape.nose)
            cubicTo(50 - front, 4 + shape.nose * 0.35f, 50 - front + 6, 4f, 50f, 4f)
            close()
        }
    }

    /** The glass all round with the roof on it, so that the pillars come by themselves. */
    private fun cabin(canvas: Canvas, shape: Shape, glassRoof: Boolean) {
        val w = shape.half
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(50 - w, shape.hood, 50 + w, shape.rear, intArrayOf(0xFF4B5D6C.toInt(), GLASS, 0xFF151C22.toInt()), null, Shader.TileMode.CLAMP)
        canvas.drawPath(Path().apply {
            moveTo(50 - w + 4, shape.hood + 3)
            quadTo(50f, shape.hood - 4, 50 + w - 4, shape.hood + 3)
            lineTo(50 + w - 3.5f, shape.rear - 3)
            quadTo(50f, shape.rear + 3, 50 - w + 3.5f, shape.rear - 3)
            close()
        }, paint)
        if (glassRoof) return
        paint.shader = LinearGradient(50 - w, 0f, 50 + w, 0f, intArrayOf(0xFFDCE3E9.toInt(), WHITE, 0xFFDCE3E9.toInt()), null, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(RectF(50 - w + 7.5f, shape.roof, 50 + w - 7.5f, shape.roofEnd), 4f, 4f, paint)
        paint.shader = null
        paint.color = WHITE
        // The pillars, from the roof's corners to the glass's.
        paint.strokeWidth = 2f
        for (side in floatArrayOf(-1f, 1f)) {
            canvas.drawLine(50 + side * (w - 9), shape.roof + 2, 50 + side * (w - 4), shape.hood + 4, paint)
            canvas.drawLine(50 + side * (w - 9), shape.roofEnd - 2, 50 + side * (w - 4), shape.rear - 4, paint)
        }
    }

    private fun lights(canvas: Canvas, kind: VehicleMarker, w: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val across = kind == VehicleMarker.EV
        for (side in floatArrayOf(-1f, 1f)) {
            paint.color = 0xFF9FD4FF.toInt()
            canvas.drawPath(Path().apply {
                moveTo(50 + side * (w - 1), 16f); lineTo(50 + side * (w - 4), 5f); lineTo(50 + side * (w - 13), 5f); lineTo(50 + side * (w - 9), 10f); close()
            }, paint)
            paint.color = TAIL
            if (!across) canvas.drawRoundRect(RectF(50 + side * (w - 7) - 6, 90f, 50 + side * (w - 7) + 6, 97f), 2f, 2f, paint)
        }
        // One bar of light from side to side.
        if (across) canvas.drawRect(50 - w, 91f, 50 + w, 94.5f, paint)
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
