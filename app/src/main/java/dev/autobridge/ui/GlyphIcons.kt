package dev.autobridge.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.min
import androidx.core.content.ContextCompat
import dev.autobridge.R
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Draws the symbol characters buttons and badges are written with ("⚙", "★", "✕") as the app's own
 * icon set, so every control has the same Material Rounded look whatever font or emoji set the
 * phone has.
 *
 * Callers keep passing the character: it stays the view's text, so code that reads or swaps it
 * (play/pause, star/unstar) works as before, and only the drawing changes. A character with no
 * entry here, such as an initial or a user's own emoji, is drawn as text.
 */
object GlyphIcons {
    private val icons: Map<String, Int> = mapOf(
        "‹" to R.drawable.ic_browser_back,
        "›" to R.drawable.ic_browser_chevron_right,
        "→" to R.drawable.ic_browser_forward,
        "✕" to R.drawable.ic_browser_close,
        "×" to R.drawable.ic_browser_close,
        "✓" to R.drawable.ic_action_done,
        "+" to R.drawable.ic_browser_add,
        "−" to R.drawable.ic_browser_remove,
        "★" to R.drawable.ic_browser_star,
        "☆" to R.drawable.ic_browser_star_border,
        "▶" to R.drawable.ic_radio_play,
        "❚❚" to R.drawable.ic_radio_pause,
        "⏸" to R.drawable.ic_radio_pause,
        "⏮" to R.drawable.ic_radio_prev,
        "⏭" to R.drawable.ic_radio_next,
        "−10" to R.drawable.ic_menu_replay_10,
        "↺10" to R.drawable.ic_menu_replay_10,
        "+10" to R.drawable.ic_menu_forward_10,
        "10↻" to R.drawable.ic_menu_forward_10,
        "♪" to R.drawable.ic_browser_music,
        "⚙" to R.drawable.ic_tile_settings,
        "🎙" to R.drawable.ic_car_mic,
        "🎚" to R.drawable.ic_radio_eq,
        "💬" to R.drawable.ic_menu_subtitles,
        "📺" to R.drawable.ic_radio_car_screen,
        "🖥" to R.drawable.ic_menu_tablet,
        "⛶" to R.drawable.ic_browser_fullscreen,
        "🡼" to R.drawable.ic_browser_fullscreen_exit,
        "↻" to R.drawable.ic_browser_reload,
        "↺" to R.drawable.ic_browser_history,
        "🕘" to R.drawable.ic_browser_history,
        "🔍" to R.drawable.ic_browser_search,
        "🗑" to R.drawable.ic_browser_delete,
        "➤" to R.drawable.ic_menu_send,
        "≡" to R.drawable.ic_radio_list,
        "☰" to R.drawable.ic_browser_menu,
        "⋯" to R.drawable.ic_browser_more,
        "▦" to R.drawable.ic_menu_grid,
        "⌂" to R.drawable.ic_car_home,
        "📁" to R.drawable.ic_tile_folder,
        "▣" to R.drawable.ic_tile_folder,
        "◱" to R.drawable.ic_tile_gallery,
        "▾" to R.drawable.ic_menu_expand,
        "▴" to R.drawable.ic_menu_collapse,
        "⌄" to R.drawable.ic_kbd_hide,
        "❮" to R.drawable.ic_kbd_cursor_left,
        "❯" to R.drawable.ic_kbd_cursor_right,
        "⇧" to R.drawable.ic_kbd_shift,
        "⇪" to R.drawable.ic_menu_capslock,
        "⌫" to R.drawable.ic_kbd_backspace,
        "⌨" to R.drawable.ic_car_keyboard,
        "🧳" to R.drawable.ic_menu_luggage,
        "📤" to R.drawable.ic_menu_backup,
        "📥" to R.drawable.ic_menu_restore,
        "⬇" to R.drawable.ic_browser_download,
        "⤓" to R.drawable.ic_browser_download,
        "⚠" to R.drawable.ic_browser_warning,
        "ⓘ" to R.drawable.ic_browser_info,
        "●" to R.drawable.ic_menu_radio_on,
        "○" to R.drawable.ic_menu_radio_off,
        "◫" to R.drawable.ic_browser_split,
        "◨" to R.drawable.ic_menu_side,
        "☕" to R.drawable.ic_browser_support,
        "🌐" to R.drawable.ic_tile_web,
        "◉" to R.drawable.ic_tile_web,
        "◈" to R.drawable.ic_menu_map,
        "▭" to R.drawable.ic_tile_mirror,
        "✦" to R.drawable.ic_browser_agent
    )

    /** Icons are drawn a little larger than the character they replace, up to this. */
    private const val SCALE = 1.3f
    private const val MAX_DP = 28

    /** Above this the character is artwork filling a panel, not a control, and is not capped. */
    private const val ARTWORK_SP = 40

    /** The icon for [glyph], or null when it is ordinary text. */
    @DrawableRes
    fun resFor(glyph: CharSequence): Int? = icons[glyph.toString()]

    /**
     * How many characters at the start of [label] are drawn as an icon: all of it for a bare
     * symbol, the symbol alone for "★ Favorites", 0 for plain text.
     */
    fun iconLength(label: CharSequence): Int {
        if (resFor(label) != null) return label.length
        val space = label.indexOf(' ')
        return if (space > 0 && resFor(label.subSequence(0, space)) != null) space else 0
    }

    /** [label] with its leading symbol, if it has one, drawn as an icon in the text's colour. */
    fun styled(context: Context, label: CharSequence): CharSequence {
        val end = iconLength(label)
        if (end == 0) return label
        val icon = resFor(label.subSequence(0, end))
            ?.let { ContextCompat.getDrawable(context, it) }?.mutate() ?: return label
        return SpannableString(label).apply {
            setSpan(IconSpan(icon, context.resources.displayMetrics.density), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /** A [TextView] whose text always goes through [styled], including when it is changed later. */
    class IconTextView(context: Context) : TextView(context) {
        override fun setText(text: CharSequence?, type: BufferType?) =
            super.setText(text?.let { styled(context, it) }, type)
    }

    private class IconSpan(private val icon: Drawable, private val density: Float) : ReplacementSpan() {
        private fun side(paint: Paint): Int {
            val wanted = paint.textSize * SCALE
            return (if (paint.textSize > ARTWORK_SP * density) wanted else min(wanted, MAX_DP * density)).roundToInt()
        }

        override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            val side = side(paint)
            if (fm != null) {
                // [fm] arrives empty or holding another run's metrics, so the line is measured from
                // the font: around the middle of its text, as tall as the text or the icon.
                val text = paint.fontMetricsInt
                val extra = maxOf(0, side - (text.descent - text.ascent))
                fm.ascent = text.ascent - extra / 2
                fm.descent = text.descent + extra - extra / 2
                // Equal room above and below, or centring the line would leave the icon off centre.
                fm.top = fm.ascent
                fm.bottom = fm.descent
            }
            return side
        }

        override fun draw(
            canvas: Canvas, text: CharSequence?, start: Int, end: Int,
            x: Float, top: Int, y: Int, bottom: Int, paint: Paint
        ) {
            val side = side(paint)
            val metrics = paint.fontMetrics
            // Alone on its line the icon sits in the middle of it; beside words, in the middle of them.
            val alone = text != null && start == 0 && end == text.length
            val centre = if (alone) (top + bottom) / 2f else y + (metrics.ascent + metrics.descent) / 2f
            icon.setTint(paint.color)
            icon.setBounds(0, 0, side, side)
            canvas.save()
            canvas.translate(x, centre - side / 2f)
            icon.draw(canvas)
            canvas.restore()
        }
    }
}

/**
 * [GlyphIcons] for Compose: the icon for [glyph] in [color], or the character itself when it has
 * none. The control around it carries the description, as it did for the character.
 */
@Composable
fun GlyphIcon(glyph: String, color: Color, fontSize: TextUnit, modifier: Modifier = Modifier) {
    val icon = GlyphIcons.resFor(glyph)
    if (icon == null) {
        Text(glyph, color = color, fontSize = fontSize, modifier = modifier)
        return
    }
    val side = with(LocalDensity.current) { min(fontSize.toDp() * GLYPH_SCALE, GLYPH_MAX) }
    Icon(painterResource(icon), contentDescription = null, tint = color, modifier = modifier.size(side))
}

private const val GLYPH_SCALE = 1.3f
private val GLYPH_MAX = androidx.compose.ui.unit.Dp(34f)
