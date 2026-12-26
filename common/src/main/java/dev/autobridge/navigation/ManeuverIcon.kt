package dev.autobridge.navigation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF

/** A maneuver arrow as a picture, for hosts that take an icon rather than a canvas. */
object ManeuverIcon {
    fun bitmap(maneuver: Maneuver?, sizePx: Int, color: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        ManeuverArrow.draw(
            Canvas(bitmap), RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), maneuver, color,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE },
            Paint(Paint.ANTI_ALIAS_FLAG), Path()
        )
        return bitmap
    }
}
