package dev.autobridge.projection.panes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.StaticLayout
import android.text.TextUtils
import androidx.core.content.ContextCompat
import dev.autobridge.R
import dev.autobridge.car.ContinueItem
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.ui.AppFonts

/** Draws the media pane in the car look: artwork, title, where it plays from, progress, buttons. */
internal class MediaPaneCard(private val context: Context) {
    enum class Control { PREVIOUS, PLAY, NEXT }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val image = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val controls = LinkedHashMap<Control, RectF>()

    fun hit(x: Float, y: Float): Control? = controls.entries.firstOrNull { it.value.contains(x, y) }?.key

    fun draw(
        canvas: Canvas, width: Float, height: Float, density: Float, look: HomeDashboardLook,
        item: ContinueItem?, art: Bitmap?, playing: Boolean, hasPrevious: Boolean, hasNext: Boolean
    ) {
        canvas.drawColor(look.background)
        controls.clear()
        val face = AppFonts.forChoice(look.font, look.thai)
        val pad = 16f * density
        val cx = width / 2f
        val inner = width - 2 * pad
        if (item == null) {
            text.typeface = Typeface.create(face, 500, false)
            text.textSize = look.text(18f) * density
            text.color = look.textSecondary
            val label = context.getString(R.string.live_map_media_idle)
            // The paint centres on x, so the wrapped block is laid out around its own middle.
            val block = StaticLayout.Builder.obtain(label, 0, label.length, text, inner.toInt().coerceAtLeast(1))
                .setMaxLines(4).setEllipsize(TextUtils.TruncateAt.END).build()
            canvas.save()
            canvas.translate(cx, (height - block.height) / 2f)
            block.draw(canvas)
            canvas.restore()
            return
        }
        val button = minOf(64f * density, height * 0.26f, inner / 4f)
        val titleSize = look.text(20f) * density
        val metaSize = look.text(15f) * density
        val below = titleSize * 1.4f + metaSize * 1.5f + 8f * density + button + pad
        val side = minOf(inner, height - below - 2 * pad).coerceAtMost(280f * density)
        var y = maxOf(pad, (height - below - pad - maxOf(side, 0f)) / 2f)
        // On a short pane the words and buttons matter more than the picture.
        if (side >= 48f * density) {
            val box = RectF(cx - side / 2f, y, cx + side / 2f, y + side)
            val radius = look.artRadius * density
            fill.color = look.accentSoft
            canvas.drawRoundRect(box, radius, radius, fill)
            if (art != null) {
                canvas.save()
                canvas.clipPath(Path().apply { addRoundRect(box, radius, radius, Path.Direction.CW) })
                val scale = minOf(side / art.width, side / art.height)
                val w = art.width * scale / 2f
                val h = art.height * scale / 2f
                canvas.drawBitmap(art, null, RectF(cx - w, box.centerY() - h, cx + w, box.centerY() + h), image)
                canvas.restore()
            } else icon(canvas, R.drawable.ic_browser_music, box.centerX(), box.centerY(), side * 0.4f, look.accent)
            y += side + pad * 0.5f
        }
        text.typeface = Typeface.create(face, 700, false)
        text.textSize = titleSize
        text.color = look.textPrimary
        y += titleSize
        canvas.drawText(fit(item.title, inner), cx, y, text)
        text.typeface = Typeface.create(face, 400, false)
        text.textSize = metaSize
        text.color = look.textSecondary
        y += metaSize * 1.4f
        canvas.drawText(fit(item.sourceLabel, inner), cx, y, text)
        y += metaSize * 0.5f
        if (item.durationMs > 0L) {
            fill.color = look.progressTrack
            val bar = 4f * density
            canvas.drawRoundRect(pad, y, width - pad, y + bar, bar, bar, fill)
            fill.color = look.accent
            val done = (item.positionMs.toFloat() / item.durationMs).coerceIn(0f, 1f)
            canvas.drawRoundRect(pad, y, pad + inner * done, y + bar, bar, bar, fill)
        }
        y += 8f * density + button / 2f
        val step = button * 1.35f
        control(canvas, Control.PREVIOUS, cx - step, y, button, look, R.drawable.ic_radio_prev, hasPrevious, false)
        control(canvas, Control.PLAY, cx, y, button, look, if (playing) R.drawable.ic_radio_pause else R.drawable.ic_radio_play, true, true)
        control(canvas, Control.NEXT, cx + step, y, button, look, R.drawable.ic_radio_next, hasNext, false)
    }

    private fun control(
        canvas: Canvas, control: Control, cx: Float, cy: Float, size: Float, look: HomeDashboardLook,
        iconId: Int, enabled: Boolean, primary: Boolean
    ) {
        fill.color = if (primary) look.accent else look.control
        canvas.drawCircle(cx, cy, size / 2f, fill)
        val tint = if (primary) look.onAccent else if (enabled) look.textPrimary else look.controlDisabledGlyph
        icon(canvas, iconId, cx, cy, size * 0.5f, tint)
        controls[control] = RectF(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f)
    }

    private fun icon(canvas: Canvas, id: Int, cx: Float, cy: Float, size: Float, tint: Int) {
        val drawable = ContextCompat.getDrawable(context, id)?.mutate() ?: return
        drawable.setTint(tint)
        drawable.setBounds((cx - size / 2).toInt(), (cy - size / 2).toInt(), (cx + size / 2).toInt(), (cy + size / 2).toInt())
        drawable.draw(canvas)
    }

    private fun fit(value: String, width: Float): String =
        TextUtils.ellipsize(value, text, width, TextUtils.TruncateAt.END).toString()
}
