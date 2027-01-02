package dev.autobridge.car

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import dev.autobridge.R
import dev.autobridge.design.DesignTokens
import dev.autobridge.design.HomeLayout
import dev.autobridge.library.HomeSection
import dev.autobridge.ui.AppFonts
import kotlin.math.roundToInt

/**
 * The glyph drawn inside a card's icon tile. One entry per home menu feature, each the same
 * resource the phone's menus use, so a feature has one icon on both screens.
 */
internal enum class HomeMenuGlyph(@DrawableRes val iconRes: Int) {
    TV(R.drawable.ic_tile_tv),
    RADIO(R.drawable.ic_tile_radio),
    GLOBE(R.drawable.ic_tile_web),
    YOUTUBE(R.drawable.ic_tile_youtube),
    YOUTUBE_MUSIC(R.drawable.ic_tile_youtube_music),
    STREAMING(R.drawable.ic_tile_streaming),
    SPLIT(R.drawable.ic_browser_split),
    DESKTOP(R.drawable.ic_browser_desktop),
    MAP(R.drawable.ic_menu_map),
    GAUGES(R.drawable.ic_tile_gauge),
    FOLDERS(R.drawable.ic_tile_folder),
    FAVORITES(R.drawable.ic_tile_favorite),
    PLAYLISTS(R.drawable.ic_tile_playlist),
    GALLERY(R.drawable.ic_tile_gallery),
    WEATHER(R.drawable.ic_tile_weather),
    MIRROR(R.drawable.ic_tile_mirror),
    APPS(R.drawable.ic_tile_apps),
    REMOTE(R.drawable.ic_tile_remote),
    SETTINGS(R.drawable.ic_tile_settings)
}

/**
 * One home menu entry: what it says, how it looks, and what it opens - an existing [section], or,
 * for a card the build flavor adds ([CarExtensions]: Multi-app, Desktop browser), its [extension].
 */
internal data class HomeMenuItem(
    val section: HomeSection?,
    val glyph: HomeMenuGlyph,
    val accent: Int,
    val extension: CarExtensionEntry? = null
) {
    /** The tile's label, from the shared [HomeSection] so the two launchers cannot drift apart. */
    fun title(context: Context): String = section?.let { HomeCards.title(context, it) } ?: extension?.title.orEmpty()

    /** For the small icons beside the map, where "Web browser" would leave every name out. */
    fun shortTitle(context: Context): String =
        if (section == HomeSection.WEB) context.getString(R.string.car_home_web_short) else title(context)

    companion object {
        /**
         * The six destinations More repeats under its home group (the home itself starts with
         * [HomeCards.default], which has the map where the web browser is here). Streaming leads: it is
         * the card that starts Netflix and the other video services, which is what the app is for,
         * and TV and Radio follow it.
         */
        val primary: List<HomeMenuItem> = listOf(
            HomeMenuItem(HomeSection.STREAMING, HomeMenuGlyph.STREAMING, HomeDashboardTheme.ACCENT_STREAMING),
            HomeMenuItem(HomeSection.TV, HomeMenuGlyph.TV, HomeDashboardTheme.ACCENT_TV),
            HomeMenuItem(HomeSection.RADIO, HomeMenuGlyph.RADIO, HomeDashboardTheme.ACCENT_RADIO),
            HomeMenuItem(HomeSection.WEB, HomeMenuGlyph.GLOBE, HomeDashboardTheme.ACCENT_WEB),
            HomeMenuItem(HomeSection.YOUTUBE, HomeMenuGlyph.YOUTUBE, HomeDashboardTheme.ACCENT_YOUTUBE),
            HomeMenuItem(
                HomeSection.YOUTUBE_MUSIC, HomeMenuGlyph.YOUTUBE_MUSIC,
                HomeDashboardTheme.ACCENT_YOUTUBE_MUSIC
            )
        )

        /** The card for [section]: a primary one as designed, any other in its section's own colour. */
        fun of(section: HomeSection): HomeMenuItem {
            primary.firstOrNull { it.section == section }?.let { return it }
            val (glyph, accent) = when (section) {
                HomeSection.TV -> HomeMenuGlyph.TV to HomeDashboardTheme.ACCENT_TV
                HomeSection.RADIO -> HomeMenuGlyph.RADIO to HomeDashboardTheme.ACCENT_RADIO
                HomeSection.WEB -> HomeMenuGlyph.GLOBE to HomeDashboardTheme.ACCENT_WEB
                HomeSection.YOUTUBE -> HomeMenuGlyph.YOUTUBE to HomeDashboardTheme.ACCENT_YOUTUBE
                HomeSection.YOUTUBE_MUSIC -> HomeMenuGlyph.YOUTUBE_MUSIC to HomeDashboardTheme.ACCENT_YOUTUBE_MUSIC
                HomeSection.STREAMING -> HomeMenuGlyph.STREAMING to HomeDashboardTheme.ACCENT_STREAMING
                HomeSection.MAP -> HomeMenuGlyph.MAP to DesignTokens.Phone.ACCENT_WEB
                HomeSection.GAUGES -> HomeMenuGlyph.GAUGES to DesignTokens.Phone.ACCENT_SYSTEM
                HomeSection.FOLDERS -> HomeMenuGlyph.FOLDERS to DesignTokens.Phone.ACCENT_FILES
                HomeSection.FAVORITES -> HomeMenuGlyph.FAVORITES to DesignTokens.Phone.ACCENT_FAVORITE
                HomeSection.PLAYLISTS -> HomeMenuGlyph.PLAYLISTS to DesignTokens.Phone.ACCENT_FILES
                HomeSection.GALLERY -> HomeMenuGlyph.GALLERY to DesignTokens.Phone.ACCENT_WEB
                HomeSection.WEATHER -> HomeMenuGlyph.WEATHER to DesignTokens.Phone.WEATHER
                HomeSection.MIRROR -> HomeMenuGlyph.MIRROR to DesignTokens.Phone.ACCENT_SYSTEM
                HomeSection.APPS -> HomeMenuGlyph.APPS to DesignTokens.Phone.ACCENT_SYSTEM
                HomeSection.REMOTE -> HomeMenuGlyph.REMOTE to DesignTokens.Phone.ACCENT_SYSTEM
                HomeSection.SETTINGS -> HomeMenuGlyph.SETTINGS to DesignTokens.Phone.ACCENT_SYSTEM
            }
            return HomeMenuItem(section, glyph, accent)
        }

        /** The [cards] chosen for the home, the gauges, then the cards the flavor adds; the Play build adds none. */
        fun forHome(
            extensions: List<CarExtensionEntry>,
            cards: List<HomeSection> = HomeCards.default
        ): List<HomeMenuItem> =
            (cards + HomeSection.GAUGES).map(::of) + extensions.mapNotNull { entry ->
                entry.homeGlyph?.let { HomeMenuItem(null, it, entry.homeAccent, extension = entry) }
            }
    }
}

/**
 * The single home menu card component: a card holding a feature's icon chip and its label.
 *
 * Every feature card goes through [draw]; only [HomeMenuItem.glyph] and [HomeMenuItem.accent]
 * differ, so chip size, padding, radius and stroke weight are identical by construction. The shape
 * follows the layout's home ([HomeDashboardLayout.kind]): a Dashboard card (chip above the label,
 * aligned to the start), a Classic tile (chip over the label, centred; the label can be hidden)
 * or a Compact row (chip, label, chevron). Colours, card style and corners come from the look.
 */
internal class HomeMenuCard(private val context: Context) {
    enum class State { NORMAL, FOCUSED, PRESSED }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val icons = HashMap<HomeMenuGlyph, Drawable?>()
    val label = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = AppFonts.bold()
        textAlign = Paint.Align.LEFT
    }
    private val rect = RectF()
    private val path = Path()

    /** [title] is resolved by the caller, which is the half of this pair that holds a Context. */
    fun draw(
        canvas: Canvas,
        bounds: MenuBox,
        item: HomeMenuItem,
        title: String,
        layout: HomeDashboardLayout,
        state: State
    ) {
        val look = layout.look
        val d = layout.density
        val radius = layout.dp(
            when (layout.kind) {
                HomeLayout.DASHBOARD -> look.cardRadius
                HomeLayout.CLASSIC -> look.tileRadius
                HomeLayout.COMPACT -> look.buttonRadius
            }
        )
        drawBody(canvas, bounds, radius, look, state, d)
        if (look.style.cornerAccent) drawAccentMark(canvas, bounds, radius, look.accent, d, hero = false)

        label.color = look.textPrimary
        label.textSize = layout.labelSize
        val metrics = label.fontMetrics
        val lineHeight = metrics.descent - metrics.ascent
        val icon = layout.chipSize
        val chip = look.chip(item.accent)
        val chipRadius = layout.dp(look.chipRadius(icon / layout.unit))

        when (layout.kind) {
            HomeLayout.DASHBOARD -> {
                // Icon chip on top, label under it, the pair centred vertically and aligned to the start.
                val gap = layout.dp(layout.profile.iconLabelGap)
                val padding = layout.dp(layout.profile.cardPadding)
                val blockTop = bounds.centerY - (icon + gap + lineHeight) / 2f
                val tile = MenuBox(bounds.left + padding, blockTop, bounds.left + padding + icon, blockTop + icon)
                drawIconTile(canvas, tile, item.glyph, chip, chipRadius, d)
                drawLabel(canvas, title, tile.left, tile.bottom + gap - metrics.ascent, bounds.width - padding * 2)
            }
            HomeLayout.CLASSIC -> {
                val labelled = look.showTileLabels || layout.besideLabels
                val gap = if (layout.besideLabels) layout.dp(HomeDashboardTheme.Dp.BESIDE_LABEL_GAP) else if (labelled) layout.dp(HomeDashboardTheme.Dp.CLASSIC_LABEL_GAP) else 0f
                val block = icon + if (labelled) gap + lineHeight else 0f
                val top = bounds.centerY - block / 2f
                val tile = MenuBox(bounds.centerX - icon / 2f, top, bounds.centerX + icon / 2f, top + icon)
                drawIconTile(canvas, tile, item.glyph, chip, chipRadius, d)
                if (labelled) {
                    val maxWidth = bounds.width - layout.dp(if (layout.besideLabels) HomeDashboardTheme.Dp.BESIDE_LABEL_GAP else HomeDashboardTheme.Dp.CLASSIC_PADDING) * 2
                    val text = TextUtils.ellipsize(title, label, maxWidth, TextUtils.TruncateAt.END)
                    val width = label.measureText(text, 0, text.length)
                    canvas.drawText(text, 0, text.length, bounds.centerX - width / 2f, tile.bottom + gap - metrics.ascent, label)
                }
            }
            HomeLayout.COMPACT -> {
                val padding = layout.dp(HomeDashboardTheme.Dp.COMPACT_ROW_PADDING)
                val inner = layout.dp(HomeDashboardTheme.Dp.COMPACT_ROW_GAP_INNER)
                val tile = MenuBox(bounds.left + padding, bounds.centerY - icon / 2f, bounds.left + padding + icon, bounds.centerY + icon / 2f)
                drawIconTile(canvas, tile, item.glyph, chip, chipRadius, d)
                val chevron = layout.dp(HomeDashboardTheme.Dp.COMPACT_CHEVRON)
                val chevronLeft = bounds.right - padding - chevron
                val textLeft = tile.right + inner
                val baseline = bounds.centerY - (metrics.ascent + metrics.descent) / 2f
                drawLabel(canvas, title, textLeft, baseline, chevronLeft - inner - textLeft)
                stroke.color = look.textTertiary
                stroke.strokeWidth = 2f * chevron / 24f
                stroke.strokeCap = Paint.Cap.ROUND
                stroke.strokeJoin = Paint.Join.ROUND
                val k = chevron / 24f
                val top = bounds.centerY - chevron / 2f
                path.reset()
                path.moveTo(chevronLeft + 9f * k, top + 6f * k)
                path.lineTo(chevronLeft + 15f * k, top + 12f * k)
                path.lineTo(chevronLeft + 9f * k, top + 18f * k)
                canvas.drawPath(path, stroke)
                stroke.strokeCap = Paint.Cap.BUTT
            }
        }
    }

    private fun drawLabel(canvas: Canvas, title: String, left: Float, baseline: Float, maxWidth: Float) {
        if (maxWidth <= 0f) return
        val text = TextUtils.ellipsize(title, label, maxWidth, TextUtils.TruncateAt.END)
        canvas.drawText(text, 0, text.length, left, baseline, label)
    }

    /**
     * The card body for [state]: the look's card fill (none for an outlined card at rest), its
     * edge for outlined and glass cards, and the accent focus ring when focused or pressed. The
     * Now Playing card is the [hero], which an Expressive preset gives a fill of its own.
     */
    fun drawBody(canvas: Canvas, bounds: MenuBox, radius: Float, look: HomeDashboardLook, state: State, d: Float, hero: Boolean = false) {
        rect.set(bounds.left, bounds.top, bounds.right, bounds.bottom)
        fill.color = when (state) {
            State.NORMAL -> if (hero) look.hero else look.card
            State.FOCUSED -> look.cardFocused
            State.PRESSED -> look.cardPressed
        }
        if ((fill.color ushr 24) != 0) canvas.drawRoundRect(rect, radius, radius, fill)
        if (state == State.NORMAL) {
            val edge = if (hero) look.heroEdge else look.cardEdge
            if (edge != fill.color) {
                stroke.color = edge
                stroke.strokeWidth = d
                inset(rect, d / 2f)
                canvas.drawRoundRect(rect, radius, radius, stroke)
            }
            return
        }
        stroke.color = HomeDashboardTheme.withAlpha(look.accent, if (state == State.PRESSED) 0.30f else 0.20f)
        stroke.strokeWidth = HomeDashboardTheme.Dp.FOCUS_GLOW * d
        canvas.drawRoundRect(rect, radius, radius, stroke)
        stroke.color = look.accent
        stroke.strokeWidth = HomeDashboardTheme.Dp.FOCUS_BORDER * d
        inset(rect, stroke.strokeWidth / 2f)
        canvas.drawRoundRect(rect, radius, radius, stroke)
    }

    /**
     * Dynamic Sport's mark, cut to the card's own corner: a slanted bar at the top right of the
     * [hero], a short one at the bottom right of a tile.
     */
    fun drawAccentMark(canvas: Canvas, bounds: MenuBox, radius: Float, color: Int, d: Float, hero: Boolean) {
        rect.set(bounds.left, bounds.top, bounds.right, bounds.bottom)
        canvas.save()
        path.reset()
        path.addRoundRect(rect, radius, radius, Path.Direction.CW)
        canvas.clipPath(path)
        fill.color = color
        path.reset()
        if (hero) {
            val w = 72f * d
            val h = 8f * d
            path.moveTo(bounds.right - w * 0.8f, bounds.top)
            path.lineTo(bounds.right, bounds.top)
            path.lineTo(bounds.right, bounds.top + h)
            path.lineTo(bounds.right - w, bounds.top + h)
            path.close()
            canvas.drawPath(path, fill)
        } else {
            canvas.drawRect(bounds.right - 28f * d, bounds.bottom - 4f * d, bounds.right, bounds.bottom, fill)
        }
        canvas.restore()
    }

    /**
     * A rounded chip in [chip]'s fill, a hairline when its style has one, and the glyph. The cards
     * and the Recently Sent rows both use it, so the two read as one family.
     */
    fun drawIconTile(canvas: Canvas, box: MenuBox, kind: HomeMenuGlyph, chip: HomeDashboardLook.Chip, radius: Float, d: Float) {
        rect.set(box.left, box.top, box.right, box.bottom)
        fill.color = chip.fill
        canvas.drawRoundRect(rect, radius, radius, fill)
        if (chip.hasEdge) {
            stroke.color = chip.edge
            stroke.strokeWidth = d
            inset(rect, d / 2f)
            canvas.drawRoundRect(rect, radius, radius, stroke)
        }

        drawGlyph(canvas, box, kind, chip.glyph)
    }

    /**
     * The same glyph, scaled into [box] instead of into a card's icon tile.
     *
     * Fallback artwork on the dashboard - the thumbnail stand-in for a row whose source publishes
     * no still - is this glyph over a tinted panel, so a card tile and a missing thumbnail are
     * drawn by one piece of code and cannot drift apart.
     */
    fun drawGlyph(canvas: Canvas, box: MenuBox, kind: HomeMenuGlyph, color: Int) {
        val icon = icons.getOrPut(kind) { ContextCompat.getDrawable(context, kind.iconRes)?.mutate() } ?: return
        val side = minOf(box.width, box.height) * GLYPH_FRACTION
        icon.setTint(color)
        icon.setBounds(0, 0, side.roundToInt(), side.roundToInt())
        canvas.save()
        canvas.translate(box.centerX - side / 2f, box.centerY - side / 2f)
        icon.draw(canvas)
        canvas.restore()
    }

    private fun inset(target: RectF, by: Float) = target.inset(by, by)

    private companion object {
        /** The glyph's share of its tile; the rest is the tile's padding. */
        const val GLYPH_FRACTION = 0.64f
    }
}
