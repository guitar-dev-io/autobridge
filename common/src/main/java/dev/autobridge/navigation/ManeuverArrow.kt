package dev.autobridge.navigation

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF

/** Maneuver arrows drawn in code, on a 100 x 100 grid, so they take any theme colour and size. */
internal object ManeuverArrow {
    fun draw(canvas: Canvas, box: RectF, maneuver: Maneuver?, color: Int, line: Paint, fill: Paint, path: Path) {
        canvas.save()
        canvas.translate(box.left, box.top)
        canvas.scale(box.width() / 100f, box.height() / 100f)
        line.color = color
        line.strokeWidth = 11f
        line.strokeCap = Paint.Cap.ROUND
        line.strokeJoin = Paint.Join.ROUND
        fill.color = color
        path.reset()

        // Left-hand shapes are the right-hand ones mirrored. The U-turn is drawn as a left one, and one
        // of unknown side goes right, as in Thailand.
        val mirrored = maneuver in setOf(Maneuver.TURN_LEFT, Maneuver.SLIGHT_LEFT, Maneuver.SHARP_LEFT, Maneuver.KEEP_LEFT,
            Maneuver.EXIT_LEFT, Maneuver.UTURN, Maneuver.UTURN_RIGHT)
        if (mirrored) canvas.scale(-1f, 1f, 50f, 50f)

        fun stem(vararg points: Float) {
            path.moveTo(points[0], points[1])
            var i = 2
            while (i < points.size) { path.lineTo(points[i], points[i + 1]); i += 2 }
            canvas.drawPath(path, line)
        }
        fun head(x: Float, y: Float, degrees: Float) {
            canvas.save()
            canvas.rotate(degrees, x, y)
            path.reset()
            path.moveTo(x, y - 17f); path.lineTo(x + 18f, y + 9f); path.lineTo(x - 18f, y + 9f); path.close()
            canvas.drawPath(path, fill)
            canvas.restore()
        }

        when (maneuver) {
            Maneuver.STRAIGHT -> { stem(50f, 90f, 50f, 28f); head(50f, 22f, 0f) }
            Maneuver.TURN_RIGHT, Maneuver.TURN_LEFT -> { stem(30f, 90f, 30f, 38f, 70f, 38f); head(76f, 38f, 90f) }
            Maneuver.SLIGHT_RIGHT, Maneuver.SLIGHT_LEFT -> { stem(36f, 90f, 36f, 56f, 62f, 30f); head(67f, 25f, 45f) }
            Maneuver.SHARP_RIGHT, Maneuver.SHARP_LEFT -> { stem(30f, 90f, 30f, 28f, 66f, 64f); head(70f, 68f, 135f) }
            Maneuver.KEEP_RIGHT, Maneuver.KEEP_LEFT -> { stem(42f, 90f, 42f, 66f, 66f, 42f, 66f, 26f); head(66f, 20f, 0f) }
            Maneuver.UTURN, Maneuver.UTURN_LEFT, Maneuver.UTURN_RIGHT -> {
                path.moveTo(68f, 90f); path.lineTo(68f, 42f)
                path.arcTo(30f, 23f, 68f, 61f, 0f, -180f, false)
                path.lineTo(30f, 62f)
                canvas.drawPath(path, line)
                head(30f, 68f, 180f)
            }
            Maneuver.ROUNDABOUT -> {
                canvas.drawCircle(50f, 48f, 21f, line)
                stem(50f, 92f, 50f, 69f); path.reset(); stem(65f, 33f, 76f, 22f); head(79f, 19f, 45f)
            }
            Maneuver.EXIT, Maneuver.EXIT_LEFT, Maneuver.EXIT_RIGHT -> { stem(38f, 90f, 38f, 12f); path.reset(); stem(38f, 62f, 68f, 32f); head(72f, 28f, 45f) }
            Maneuver.MERGE -> { stem(50f, 90f, 50f, 28f); path.reset(); stem(24f, 88f, 50f, 56f); head(50f, 22f, 0f) }
            Maneuver.DESTINATION -> {
                path.moveTo(50f, 92f)
                path.cubicTo(38f, 70f, 24f, 56f, 24f, 38f)
                path.arcTo(24f, 12f, 76f, 64f, 180f, 180f, false)
                path.cubicTo(76f, 56f, 62f, 70f, 50f, 92f)
                canvas.drawPath(path, line)
                canvas.drawCircle(50f, 38f, 9f, fill)
            }
            null -> canvas.drawCircle(50f, 50f, 14f, fill)
        }
        canvas.restore()
    }
}
