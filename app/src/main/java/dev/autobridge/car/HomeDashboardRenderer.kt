package dev.autobridge.car

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import dev.autobridge.design.DesignTokens
import dev.autobridge.design.PresetStyle
import dev.autobridge.R
import dev.autobridge.design.HomeLayout
import dev.autobridge.design.ThemeHolder
import dev.autobridge.design.AppearanceSpec
import dev.autobridge.design.Wallpaper
import dev.autobridge.ui.appearance.WallDevice
import dev.autobridge.ui.appearance.WallpaperPainter
import dev.autobridge.ui.appearance.WallpaperPhoto
import dev.autobridge.settings.AppearanceStore
import dev.autobridge.obd.Heading
import dev.autobridge.obd.Zone
import dev.autobridge.obd.ZoneColors
import kotlin.math.min
import kotlin.math.roundToInt
import dev.autobridge.ui.AppFonts
import dev.autobridge.display.SystemReading
import dev.autobridge.display.SystemStats
import java.util.Locale

/**
 * Paints the whole AutoBridge home onto the car surface: background, header, the Now Playing card
 * with its controls (or its empty state), the quick-access card grid, the Recently Sent row with the
 * queue button and, only when the column cannot fit, the scroll buttons.
 *
 * Android Auto's own chrome — the side rail, the bottom bar, the clock and the status icons —
 * lives outside this surface and is never drawn or imitated here. The one host control this screen
 * uses is the action strip, which the host itself draws.
 *
 * Every Paint, Path and Typeface is built once and reused; the only per-frame allocations are the
 * ellipsized CharSequences, and the two-line hero title and fallback-artwork gradients are cached.
 * The dashboard re-renders on every scroll pixel, so nothing here may decode a drawable or build a
 * shader inside a frame.
 */
internal class HomeDashboardRenderer(private val context: Context) {

    /**
     * @param focused index of the quick-access card to show as focused, or -1.
     * @param pressed the region currently flashing under a finger, or null.
     * @param playing the Now Playing item is the live session and is playing: the centre button
     *   shows pause and the caption says so.
     * @param paused it is the live session, paused: the caption says "Paused" rather than "Continue".
     * @param nextEnabled there is something for the next button to play.
     */
    data class State(
        val focused: Int = -1,
        val pressed: HomeHit? = null,
        val scroll: Float = 0f,
        val playing: Boolean = false,
        val paused: Boolean = false,
        val nextEnabled: Boolean = false,
        /** CPU, memory and temperature for the header; null hides the line. */
        val status: SystemReading? = null,
        /** The car's readings, drawn where the layout has a place for them. */
        val vehicle: HomeVehicleLine? = null,
        /** Degrees the car points, for the header's compass tape; null draws none. */
        val heading: Float? = null
    )

    /** Resolves a thumbnail URL to a decoded bitmap, or null while there is none to draw. */
    fun interface Thumbnails {
        fun bitmap(url: String?): Bitmap?
    }

    private val logo: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_autobridge_launcher)
    private val card = HomeMenuCard(context)

    private val wordmark = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sectionTitle = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val pillText = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val emptyTitle = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val heroTitle = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val caption = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val title = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val meta = TextPaint(Paint.ANTI_ALIAS_FLAG)
    /** The header's system line: figures keep their width as they change, so the line does not shake. */
    private val statusPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { fontFeatureSettings = "tnum" }

    /** The family the paints above were last given; see [syncFonts]. */
    private var fontFace: Typeface? = null

    init {
        syncFonts()
    }

    /**
     * Gives the text paints the car's font: the Appearance family and Thai style, or the defaults
     * when "Use this look on Android Auto" is off. Cheap when nothing changed (one lookup), so it
     * runs before every measure and draw, and a font picked on the phone shows on the next frame.
     */
    private fun syncFonts() {
        val spec = ThemeHolder.spec
        val car = if (spec.carSameLook) spec else AppearanceSpec.DEFAULT
        val face = AppFonts.forChoice(car.font, car.thai)
        if (face === fontFace && face != null) return
        fontFace = face
        val bold = Typeface.create(face, 700, false)
        val medium = Typeface.create(face, 500, false)
        val regular = Typeface.create(face, 400, false)
        listOf(wordmark, sectionTitle, pillText, emptyTitle, heroTitle, card.label).forEach { it.typeface = bold }
        title.typeface = medium
        statusPaint.typeface = medium
        listOf(caption, meta).forEach { it.typeface = regular }
        heroTitleLayout = null
        heroTitleKey = null
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    /** Dashed outline of the empty states; its dash is set per frame from the layout's scale. */
    private val dashed = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var dashUnit = 0f
    private val image = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val artworkPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val rect = RectF()
    private val source = Rect()
    private val path = Path()
    private val chevron = Path()

    /** Fallback-artwork ramps, keyed by accent and rounded height; see [artworkShader]. */
    private val shaders = HashMap<Long, LinearGradient>()
    /** The card colour [shaders] were mixed with; a new one empties the cache. */
    private var shaderSurface = 0

    /** The look's wallpaper with its dim, drawn once per look and surface size; see [wallpaper]. */
    private var wallpaperBitmap: Bitmap? = null
    private var wallpaperKey: String? = null

    /** The look this frame paints with; set at the top of [draw]. */
    private var look = HomeDashboardLook.DEFAULT

    /** The hero title wrapped to two lines, kept until its text, width or size changes. */
    private var heroTitleLayout: StaticLayout? = null
    private var heroTitleKey: String? = null

    /** Card label width at a text size, measured with the exact paint the cards draw with. */
    fun measureLabel(text: String, size: Float): Float {
        syncFonts()
        card.label.textSize = size
        return card.label.measureText(text)
    }

    fun draw(
        canvas: Canvas,
        layout: HomeDashboardLayout,
        items: List<HomeMenuItem>,
        content: HomeDashboardContent,
        state: State,
        thumbnails: Thumbnails
    ) {
        syncFonts()
        applyLook(layout.look)
        drawBackground(canvas)
        if (layout.header) drawHeader(canvas, layout)
        val compassEnd = if (layout.header) state.heading?.let { drawCompass(canvas, layout, it) } else null
        if (layout.header) state.status?.let { drawStatus(canvas, layout, it, compassEnd) }
        val vehiclePressed = state.pressed?.region == HomeRegion.VEHICLE
        layout.vehicleHeader?.let { box -> state.vehicle?.let { drawVehicleHeader(canvas, box, layout, it, vehiclePressed) } }

        canvas.save()
        val viewport = layout.viewport
        // Room for the focus halo, which straddles the card edge.
        val halo = HomeDashboardTheme.Dp.FOCUS_GLOW * layout.density
        canvas.clipRect(viewport.left - halo, viewport.top, viewport.right + halo, viewport.bottom + halo)
        canvas.translate(0f, -state.scroll)

        val hero = layout.hero
        val item = content.continueWatching
        if (hero != null && item != null) drawHero(canvas, hero, layout, item, state, thumbnails)
        layout.emptyHero?.let { drawEmptyHero(canvas, it, layout) }
        val stationPressed = state.pressed?.region == HomeRegion.LAST_STATION
        content.lastStation?.let { last ->
            layout.station?.let { drawStation(canvas, it, layout, last, stationPressed, thumbnails) }
            layout.stationStrip?.let { drawStationStrip(canvas, it, layout, last, stationPressed, thumbnails) }
        }
        val strip = layout.strip
        if (strip != null && item != null) drawStrip(canvas, strip, layout, item, state, thumbnails)
        layout.emptyStrip?.let { drawEmptyStrip(canvas, it, layout) }

        items.forEachIndexed { index, menuItem ->
            val bounds = layout.cards.getOrNull(index) ?: return@forEachIndexed
            val cardState = when {
                state.pressed?.region == HomeRegion.QUICK_ACCESS && state.pressed.index == index ->
                    HomeMenuCard.State.PRESSED
                index == state.focused -> HomeMenuCard.State.FOCUSED
                else -> HomeMenuCard.State.NORMAL
            }
            card.draw(canvas, bounds, menuItem, if (layout.besideLabels) menuItem.shortTitle(context) else menuItem.title(context), layout, cardState)
        }

        layout.moreCard?.let { box ->
            val morePressed = state.pressed?.region == HomeRegion.MENU_MORE
            card.draw(
                canvas, box, MORE, context.getString(R.string.car_home_more), layout,
                if (morePressed) HomeMenuCard.State.PRESSED else HomeMenuCard.State.NORMAL
            )
        }

        if (layout.kind == HomeLayout.DASHBOARD) drawRecent(canvas, layout, content, state, thumbnails)
        layout.vehicleStrip?.let { box -> state.vehicle?.let { drawVehicleStrip(canvas, box, layout, it, vehiclePressed) } }

        canvas.restore()

        layout.scrollUp?.let { drawScrollButton(canvas, it, layout, up = true, enabled = state.scroll > 0f) }
        layout.scrollDown?.let {
            drawScrollButton(canvas, it, layout, up = false, enabled = state.scroll < layout.maxScroll)
        }
    }

    // --------------------------------------------------------------------------- background

    /** Text colours that only change with the look; sizes are set where each text is drawn. */
    private fun applyLook(next: HomeDashboardLook) {
        look = next
        sectionTitle.color = next.textSection
        emptyTitle.color = next.textPrimary
        heroTitle.color = next.textPrimary
        title.color = next.textPrimary
        meta.color = next.textSecondary
    }

    /** The theme background, then the wallpaper and its dim when the look shows one on the car. */
    private fun drawBackground(canvas: Canvas) {
        canvas.drawColor(look.background)
        if (look.wallpaper == Wallpaper.NONE) return
        wallpaper(canvas.width, canvas.height)?.let { canvas.drawBitmap(it, 0f, 0f, null) }
    }

    /**
     * The wallpaper at the surface's size, dim included, painted once and kept until the look or
     * the size changes: the dashboard repaints on every scroll pixel and must not build gradients,
     * blur an image or decode a photo inside a frame. "Your photo" is also redrawn when the file
     * changes.
     */
    private fun wallpaper(width: Int, height: Int): Bitmap? {
        if (width <= 0 || height <= 0) return null
        val photo = if (look.wallpaper == Wallpaper.CUSTOM) AppearanceStore.customWallpaperFile(context) else null
        val key = "${look.wallpaperLook}|${look.palette}|$width|$height|${photo?.lastModified()}"
        if (key == wallpaperKey) return wallpaperBitmap
        wallpaperKey = key
        wallpaperBitmap?.recycle()
        wallpaperBitmap = runCatching {
            WallpaperPainter.render(
                width, height, look.wallpaperLook, WallDevice.CAR, look.palette,
                context.resources.displayMetrics.density.coerceAtLeast(1f),
                if (look.wallpaper == Wallpaper.CUSTOM) WallpaperPhoto.decode(context, width) else null
            )
        }
            .onFailure { android.util.Log.w(TAG, "wallpaper failed: ${it.message}") }
            .getOrNull()
        return wallpaperBitmap
    }

    /** Recently Sent rows: a step rounder than the look's buttons, as the design draws them. */
    private fun rowRadius(layout: HomeDashboardLayout) = layout.dp(look.buttonRadius + 4f)

    // ------------------------------------------------------------------------------- header

    private fun drawHeader(canvas: Canvas, layout: HomeDashboardLayout) {
        val box = layout.logo
        logo?.setBounds(box.left.toInt(), box.top.toInt(), box.right.toInt(), box.bottom.toInt())
        logo?.draw(canvas)

        wordmark.textSize = layout.titleSize
        val metrics = wordmark.fontMetrics
        // Centre the cap-height block on the logo, not the full ascent/descent box.
        val baseline = box.centerY - (metrics.ascent + metrics.descent) / 2f
        wordmark.color = look.textPrimary
        canvas.drawText(WORD_AUTO, layout.titleX, baseline, wordmark)
        wordmark.color = look.accent
        canvas.drawText(WORD_BRIDGE, layout.titleX + wordmark.measureText(WORD_AUTO), baseline, wordmark)
    }

    /**
     * "CPU 12% · RAM 61% · 38°C", right-aligned on the header line. The temperature turns warm or
     * hot with the system's thermal status; when the line would run into the wordmark, CPU then
     * RAM are dropped so the temperature, the figure that matters on a hot dashboard, stays.
     */
    private fun drawStatus(canvas: Canvas, layout: HomeDashboardLayout, reading: SystemReading, after: Float?) {
        statusPaint.textSize = layout.sp(HomeDashboardTheme.Dp.EMPTY_HINT)
        val heat = when (reading.heat) {
            SystemStats.Heat.OK -> look.textSecondary
            SystemStats.Heat.WARM -> look.palette.warn
            SystemStats.Heat.HOT -> look.palette.danger
        }
        val parts = ArrayList<Pair<String, Int>>(3)
        reading.cpuPercent?.let { parts += "CPU $it%" to look.textSecondary }
        parts += "RAM ${reading.ramPercent}%" to look.textSecondary
        reading.tempC?.let { parts += String.format(Locale.US, "%.0f\u00B0C", it) to heat }

        val separator = "  \u00B7  "
        val separatorWidth = statusPaint.measureText(separator)
        fun width(list: List<Pair<String, Int>>) =
            list.sumOf { statusPaint.measureText(it.first).toDouble() }.toFloat() + separatorWidth * (list.size - 1).coerceAtLeast(0)

        wordmark.textSize = layout.titleSize
        val titleEnd = layout.titleX + wordmark.measureText(WORD_AUTO + WORD_BRIDGE)
        val right = layout.vehicleHeader?.let { it.left - layout.dp(16f) } ?: layout.headerRight
        val room = right - (after ?: titleEnd) - layout.dp(16f)
        while (parts.size > 1 && width(parts) > room) parts.removeAt(0)
        if (width(parts) > room) return

        val metrics = statusPaint.fontMetrics
        val baseline = layout.logo.centerY - (metrics.ascent + metrics.descent) / 2f
        var x = right - width(parts)
        parts.forEachIndexed { i, (text, color) ->
            if (i > 0) {
                statusPaint.color = look.textSecondary
                canvas.drawText(separator, x, baseline, statusPaint)
                x += separatorWidth
            }
            statusPaint.color = color
            canvas.drawText(text, x, baseline, statusPaint)
            x += statusPaint.measureText(text)
        }
    }

    // ------------------------------------------------------------------------------ compass

    /**
     * The point the car faces, then a tape of marks sliding under a fixed needle. It takes the room
     * after the wordmark and the status line makes do with what is left; on a header with no room
     * for both, nothing is drawn. Returns where it ends.
     */
    private fun drawCompass(canvas: Canvas, layout: HomeDashboardLayout, heading: Float): Float? {
        wordmark.textSize = layout.titleSize
        val left = layout.titleX + wordmark.measureText(WORD_AUTO + WORD_BRIDGE) + layout.dp(20f)
        val right = layout.vehicleHeader?.let { it.left - layout.dp(16f) } ?: layout.headerRight
        val width = min(layout.dp(COMPASS_WIDTH), right - left - layout.dp(COMPASS_SPARE))
        if (width < layout.dp(COMPASS_MIN_WIDTH)) return null

        val box = layout.logo
        val name = Heading.point(heading)
        pillText.textSize = layout.sp(HomeDashboardTheme.Dp.SECTION_TITLE)
        pillText.color = look.accent
        canvas.drawText(name, left, baselineIn(pillText, box), pillText)

        val tapeLeft = left + layout.dp(COMPASS_NAME)
        val tapeWidth = width - layout.dp(COMPASS_NAME)
        meta.textSize = layout.sp(HomeDashboardTheme.Dp.VEHICLE_NAME)
        val labelBaseline = box.top - meta.fontMetrics.ascent
        fill.color = look.textSecondary
        CompassTape.ticks(heading).forEach { tick ->
            val x = tapeLeft + tick.position * tapeWidth
            val length = box.height * if (tick.label != null) 0.32f else 0.18f
            val half = layout.dp(1f)
            canvas.drawRect(x - half, box.bottom - length, x + half, box.bottom, fill)
            val label = tick.label ?: return@forEach
            val half2 = meta.measureText(label) / 2f
            if (x - half2 < tapeLeft || x + half2 > tapeLeft + tapeWidth) return@forEach
            meta.color = if (label == "N") look.accent else look.textPrimary
            canvas.drawText(label, x - half2, labelBaseline, meta)
        }
        val centre = tapeLeft + tapeWidth / 2f
        fill.color = look.accent
        canvas.drawRect(centre - layout.dp(2f), box.bottom - box.height * 0.5f, centre + layout.dp(2f), box.bottom, fill)
        meta.color = look.textSecondary
        return left + width
    }

    // ------------------------------------------------------------------------- The car's readings

    private fun zoneColor(zone: Zone): Int =
        if (zone == Zone.NORMAL) look.textPrimary else look.hue(ZoneColors.of(zone))

    /** One equal column per reading: its name over its number, with the gauge icon in front. */
    private fun drawVehicleStrip(canvas: Canvas, box: MenuBox, layout: HomeDashboardLayout, line: HomeVehicleLine, pressed: Boolean) {
        card.drawBody(
            canvas, box, rowRadius(layout), look,
            if (pressed) HomeMenuCard.State.PRESSED else HomeMenuCard.State.NORMAL, layout.density
        )
        val pad = layout.dp(HomeDashboardTheme.Dp.VEHICLE_PADDING)
        val icon = layout.dp(HomeDashboardTheme.Dp.VEHICLE_ICON)
        drawIcon(canvas, Icon.GAUGE.res, box.left + pad, box.centerY - icon / 2f, icon, look.accent)
        val chevron = layout.dp(HomeDashboardTheme.Dp.SECTION_CHEVRON)
        drawIcon(canvas, Icon.CHEVRON.res, box.right - pad - chevron, box.centerY - chevron / 2f, chevron, look.textSecondary)
        var left = box.left + pad * 2f + icon
        val right = box.right - pad * 1.5f - chevron
        if (line.demo) left += drawDemo(canvas, left, box, layout) + pad

        meta.color = look.textSecondary
        if (line.readings.isEmpty()) {
            meta.textSize = layout.sp(HomeDashboardTheme.Dp.ROW_TITLE)
            drawEllipsized(canvas, line.status, meta, left, right, box.top, box.height)
            return
        }
        // Fewer readings on a narrow strip, rather than names cut to nothing.
        val count = ((right - left) / layout.sp(VEHICLE_COLUMN_MIN)).toInt().coerceIn(1, line.readings.size)
        val step = (right - left) / count
        dangerFirst(line.readings).take(count).forEachIndexed { index, reading ->
            val x = left + step * index
            val end = x + step - pad * 0.6f
            meta.textSize = layout.sp(HomeDashboardTheme.Dp.VEHICLE_NAME)
            emptyTitle.textSize = layout.sp(HomeDashboardTheme.Dp.VEHICLE_VALUE)
            val nameLine = lineHeight(meta) * 0.95f
            val valueLine = lineHeight(emptyTitle) * 0.95f
            val top = box.centerY - (nameLine + valueLine) / 2f
            drawEllipsized(canvas, reading.name, meta, x, end, top, nameLine)
            emptyTitle.color = zoneColor(reading.zone)
            val baseline = baselineIn(emptyTitle, MenuBox(x, top + nameLine, end, top + nameLine + valueLine))
            canvas.drawText(reading.value, x, baseline, emptyTitle)
            canvas.drawText(reading.unit, x + emptyTitle.measureText(reading.value) + layout.dp(5f), baseline, meta)
        }
        emptyTitle.color = look.textPrimary
    }

    /** "Coolant 63 °C   Battery 14.3 V" in a pill on the header line, as many as fit whole. */
    private fun drawVehicleHeader(canvas: Canvas, box: MenuBox, layout: HomeDashboardLayout, line: HomeVehicleLine, pressed: Boolean) {
        val pad = layout.dp(14f)
        val gap = layout.dp(6f)
        val between = layout.dp(18f)
        val icon = layout.dp(HomeDashboardTheme.Dp.QUEUE_PILL_ICON)
        meta.textSize = layout.sp(HomeDashboardTheme.Dp.VEHICLE_NAME)
        pillText.textSize = layout.sp(HomeDashboardTheme.Dp.SECTION_TITLE)
        fun width(r: HomeVehicleLine.Reading) =
            meta.measureText(r.name) + gap + pillText.measureText(r.value) + gap * 0.6f + meta.measureText(r.unit)

        val demoWidth = if (line.demo) demoWidth(layout) + gap else 0f
        val room = box.width - pad * 2f - icon - gap - demoWidth
        val shown = ArrayList<HomeVehicleLine.Reading>()
        var used = 0f
        for (reading in dangerFirst(line.readings)) {
            val next = width(reading) + if (shown.isEmpty()) 0f else between
            if (used + next > room) break
            shown += reading
            used += next
        }
        if (shown.isEmpty()) used = min(room, meta.measureText(line.status))

        // The pill hugs what it says; the tap target stays the whole place.
        var x = box.right - pad - used - demoWidth - gap - icon
        rect.set(x - pad, box.top, box.right, box.bottom)
        fill.color = if (pressed) look.controlPressed else look.control
        canvas.drawRoundRect(rect, box.height / 2f, box.height / 2f, fill)
        drawIcon(canvas, Icon.GAUGE.res, x, box.centerY - icon / 2f, icon, look.accent)
        x += icon + gap
        if (line.demo) x += drawDemo(canvas, x, box, layout) + gap
        meta.color = look.textSecondary
        meta.textSize = layout.sp(HomeDashboardTheme.Dp.VEHICLE_NAME)
        if (shown.isEmpty()) {
            drawEllipsized(canvas, line.status, meta, x, box.right - pad + 1f, box.top, box.height)
            return
        }
        val baseline = baselineIn(meta, box)
        shown.forEach { reading ->
            canvas.drawText(reading.name, x, baseline, meta)
            x += meta.measureText(reading.name) + gap
            pillText.color = zoneColor(reading.zone)
            canvas.drawText(reading.value, x, baseline, pillText)
            x += pillText.measureText(reading.value) + gap * 0.6f
            canvas.drawText(reading.unit, x, baseline, meta)
            x += meta.measureText(reading.unit) + between
        }
    }

    /** A reading in danger must not be the one left out for want of room. */
    private fun dangerFirst(readings: List<HomeVehicleLine.Reading>) = readings.sortedByDescending { it.zone == Zone.DANGER }

    private fun demoWidth(layout: HomeDashboardLayout): Float {
        caption.textSize = layout.sp(HomeDashboardTheme.Dp.VEHICLE_NAME)
        return caption.measureText(context.getString(R.string.obd_demo_badge))
    }

    private fun drawDemo(canvas: Canvas, left: Float, box: MenuBox, layout: HomeDashboardLayout): Float {
        val width = demoWidth(layout)
        caption.color = look.accent
        canvas.drawText(context.getString(R.string.obd_demo_badge), left, baselineIn(caption, box), caption)
        return width
    }

    // ------------------------------------------------------------------------- Now Playing

    private fun drawHero(
        canvas: Canvas,
        hero: HeroBoxes,
        layout: HomeDashboardLayout,
        item: ContinueItem,
        state: State,
        thumbnails: Thumbnails
    ) {
        val cardPressed = state.pressed?.region == HomeRegion.CONTINUE
        card.drawBody(
            canvas, hero.card, heroRadius(layout), look,
            if (cardPressed) HomeMenuCard.State.PRESSED else HomeMenuCard.State.NORMAL, layout.density, hero = true
        )
        if (look.style.cornerAccent) card.drawAccentMark(canvas, hero.card, heroRadius(layout), look.accent, layout.density, hero = true)

        drawThumbnail(canvas, hero.art, layout.dp(look.artRadius), item.artwork, thumbnails)

        // Caption ("YouTube · Now playing") in the source's accent, then the title on up to two lines.
        caption.textSize = layout.sp(HomeDashboardTheme.Dp.HERO_CAPTION)
        caption.color = look.hue(item.artwork.accent)
        heroTitle.textSize = layout.sp(layout.profile.heroTitle)
        val captionText = captionText(item, state)
        val captionLine = lineHeight(caption)
        val wrapped = heroTitleLayout(item.title, hero.text.width.toInt())
        // Thai vowels and tone marks rise above the title's own line, into the caption without this.
        val gap = layout.dp(4f)
        val block = captionLine + gap + wrapped.height
        var y = hero.text.centerY - block / 2f
        drawEllipsized(canvas, captionText, caption, hero.text.left, hero.text.right, y, captionLine)
        y += captionLine + gap
        canvas.save()
        canvas.translate(hero.text.left, y)
        wrapped.draw(canvas)
        canvas.restore()

        // Progress bar and the two times under it. No bar when nobody reported a duration.
        val bar = hero.progress
        val barRadius = bar.height / 2f
        fill.color = look.progressTrack
        rect.set(bar.left, bar.top, bar.right, bar.bottom)
        canvas.drawRoundRect(rect, barRadius, barRadius, fill)
        item.progress?.let { progress ->
            fill.color = look.accent
            rect.set(bar.left, bar.top, bar.left + bar.width * progress, bar.bottom)
            canvas.drawRoundRect(rect, barRadius, barRadius, fill)
        }
        meta.textSize = layout.sp(HomeDashboardTheme.Dp.HERO_TIME)
        val timesBaseline = baselineIn(meta, hero.times)
        canvas.drawText(HomeDashboardClock.clock(item.positionMs), hero.times.left, timesBaseline, meta)
        HomeDashboardClock.duration(item.durationMs)?.let {
            canvas.drawText(it, hero.times.right - meta.measureText(it), timesBaseline, meta)
        }

        val pressed = state.pressed?.region
        drawControl(canvas, hero.previous, layout, Glyph.PREVIOUS, primary = false, enabled = true,
            pressed = pressed == HomeRegion.CONTROL_PREVIOUS)
        drawControl(canvas, hero.play, layout, if (state.playing) Glyph.PAUSE else Glyph.PLAY, primary = true,
            enabled = true, pressed = pressed == HomeRegion.CONTROL_PLAY)
        drawControl(canvas, hero.next, layout, Glyph.NEXT, primary = false, enabled = state.nextEnabled,
            pressed = pressed == HomeRegion.CONTROL_NEXT)
    }

    /**
     * The last radio station in the Now Playing slot: the card as it is while playing, less the
     * progress and the other two buttons, which would have nothing to act on.
     */
    private fun drawStation(
        canvas: Canvas,
        boxes: HeroBoxes,
        layout: HomeDashboardLayout,
        station: LastStation,
        pressed: Boolean,
        thumbnails: Thumbnails
    ) {
        card.drawBody(
            canvas, boxes.card, heroRadius(layout), look,
            if (pressed) HomeMenuCard.State.PRESSED else HomeMenuCard.State.NORMAL, layout.density, hero = true
        )
        if (look.style.cornerAccent) card.drawAccentMark(canvas, boxes.card, heroRadius(layout), look.accent, layout.density, hero = true)
        drawThumbnail(canvas, boxes.art, layout.dp(look.artRadius), station.artwork, thumbnails)

        caption.textSize = layout.sp(HomeDashboardTheme.Dp.HERO_CAPTION)
        caption.color = look.hue(station.artwork.accent)
        heroTitle.textSize = layout.sp(layout.profile.heroTitle)
        val captionLine = lineHeight(caption)
        val wrapped = heroTitleLayout(station.title, boxes.text.width.toInt())
        var y = boxes.text.centerY - (captionLine + wrapped.height) / 2f
        drawEllipsized(canvas, context.getString(R.string.car_home_last_station), caption, boxes.text.left, boxes.text.right, y, captionLine)
        y += captionLine
        canvas.save()
        canvas.translate(boxes.text.left, y)
        wrapped.draw(canvas)
        canvas.restore()

        drawControl(canvas, boxes.play, layout, Glyph.PLAY, primary = true, enabled = true, pressed = pressed)
        // What the button does, in the place the progress and its times have while playing.
        val top = maxOf(boxes.art.bottom, boxes.text.bottom)
        val hint = context.getString(R.string.car_home_last_station_hint)
        meta.textSize = layout.sp(HomeDashboardTheme.Dp.EMPTY_HINT)
        val line = lineHeight(meta)
        if (boxes.play.top - top >= line) {
            val width = min(meta.measureText(hint), boxes.times.width)
            val left = boxes.card.centerX - width / 2f
            val center = (top + boxes.play.top) / 2f
            drawEllipsized(canvas, hint, meta, left, left + width + 1f, center - line / 2f, line)
        }
    }

    /** [drawStation] on the compact home's strip. */
    private fun drawStationStrip(
        canvas: Canvas,
        strip: StripBoxes,
        layout: HomeDashboardLayout,
        station: LastStation,
        pressed: Boolean,
        thumbnails: Thumbnails
    ) {
        rect.set(strip.card.left, strip.card.top, strip.card.right, strip.card.bottom)
        fill.color = if (pressed) look.controlPressed else look.control
        val radius = layout.dp(look.buttonRadius)
        canvas.drawRoundRect(rect, radius, radius, fill)
        drawThumbnail(canvas, strip.art, layout.dp(look.chipRadius(HomeDashboardTheme.Dp.COMPACT_STRIP_ART)), station.artwork, thumbnails)
        title.textSize = layout.sp(HomeDashboardTheme.Dp.COMPACT_TITLE)
        meta.textSize = layout.sp(HomeDashboardTheme.Dp.COMPACT_META)
        val titleLine = lineHeight(title)
        val metaLine = lineHeight(meta)
        val top = strip.text.centerY - (titleLine + metaLine) / 2f
        drawEllipsized(canvas, station.title, title, strip.text.left, strip.text.right, top, titleLine)
        drawEllipsized(canvas, context.getString(R.string.car_home_last_station), meta, strip.text.left, strip.text.right, top + titleLine, metaLine)
        drawControl(canvas, strip.play, layout, Glyph.PLAY, primary = true, enabled = true, pressed = pressed)
    }

    /** "YouTube · Now playing": the source, then whether it plays, is paused or can be resumed. */
    private fun captionText(item: ContinueItem, state: State): String {
        val status = context.getString(
            when {
                state.playing -> R.string.car_home_now_playing
                state.paused -> R.string.car_home_paused
                else -> R.string.car_home_continue_watching
            }
        )
        return listOf(item.sourceLabel, status).filter { it.isNotBlank() }.joinToString(" · ")
    }

    /**
     * The Now Playing card and its empty state are a step rounder than the grid's cards, except
     * under an Expressive preset, whose cards share one radius.
     */
    private fun heroRadius(layout: HomeDashboardLayout) =
        layout.dp(look.cardRadius + if (look.style == PresetStyle.BASE) HERO_EXTRA_RADIUS else 0f)

    // ------------------------------------------------------------- Compact now-playing strip

    private fun drawStrip(
        canvas: Canvas,
        strip: StripBoxes,
        layout: HomeDashboardLayout,
        item: ContinueItem,
        state: State,
        thumbnails: Thumbnails
    ) {
        val pressed = state.pressed?.region
        rect.set(strip.card.left, strip.card.top, strip.card.right, strip.card.bottom)
        fill.color = if (pressed == HomeRegion.CONTINUE) look.controlPressed else look.control
        val radius = layout.dp(look.buttonRadius)
        canvas.drawRoundRect(rect, radius, radius, fill)

        drawThumbnail(canvas, strip.art, layout.dp(look.chipRadius(HomeDashboardTheme.Dp.COMPACT_STRIP_ART)), item.artwork, thumbnails)

        title.textSize = layout.sp(HomeDashboardTheme.Dp.COMPACT_TITLE)
        meta.textSize = layout.sp(HomeDashboardTheme.Dp.COMPACT_META)
        val titleLine = lineHeight(title)
        val metaLine = lineHeight(meta)
        var y = strip.text.centerY - (titleLine + metaLine) / 2f
        drawEllipsized(canvas, item.title, title, strip.text.left, strip.text.right, y, titleLine)
        y += titleLine
        drawEllipsized(canvas, captionText(item, state), meta, strip.text.left, strip.text.right, y, metaLine)

        drawControl(canvas, strip.play, layout, if (state.playing) Glyph.PAUSE else Glyph.PLAY, primary = true,
            enabled = true, pressed = pressed == HomeRegion.CONTROL_PLAY)
    }

    /** The strip's place with nothing to play: an outline that says so, not a button. */
    private fun drawEmptyStrip(canvas: Canvas, box: MenuBox, layout: HomeDashboardLayout) {
        dashedRoundRect(canvas, box, layout.dp(look.buttonRadius), look.emptyOutline, layout)
        val iconSize = layout.dp(24f)
        val start = box.left + layout.dp(24f)
        drawIcon(canvas, Icon.PHONE.res, start, box.centerY - iconSize / 2f, iconSize, look.textDisabled)
        meta.textSize = layout.sp(HomeDashboardTheme.Dp.COMPACT_META)
        meta.color = look.textDisabled
        drawEllipsized(
            canvas, context.getString(R.string.car_home_nothing_playing), meta,
            start + iconSize + layout.dp(16f), box.right - layout.dp(20f), box.top, box.height
        )
        meta.color = look.textSecondary
    }

    private enum class Glyph(@DrawableRes val res: Int) {
        PREVIOUS(R.drawable.ic_radio_prev),
        PLAY(R.drawable.ic_radio_play),
        PAUSE(R.drawable.ic_radio_pause),
        NEXT(R.drawable.ic_radio_next)
    }

    private fun drawControl(
        canvas: Canvas,
        box: MenuBox,
        layout: HomeDashboardLayout,
        glyph: Glyph,
        primary: Boolean,
        enabled: Boolean,
        pressed: Boolean
    ) {
        val radius = box.width / 2f
        fill.color = when {
            primary && pressed -> HomeDashboardTheme.mix(look.accent, look.textPrimary, 0.35f)
            primary -> look.accent
            pressed -> look.controlPressed
            else -> look.control
        }
        canvas.drawCircle(box.centerX, box.centerY, radius, fill)
        // An Expressive hero has a tint of its own, close enough to the button's to lose it.
        if (!primary && look.style != PresetStyle.BASE) {
            val ring = layout.dp(1f)
            fill.color = look.emptyPillOutline
            fill.style = Paint.Style.STROKE
            fill.strokeWidth = ring
            canvas.drawCircle(box.centerX, box.centerY, radius - ring / 2f, fill)
            fill.style = Paint.Style.FILL
        }

        val color = when {
            primary -> look.onAccent
            enabled -> look.textPrimary
            else -> look.controlDisabledGlyph
        }
        val size = layout.dp(if (primary) HomeDashboardTheme.Dp.CONTROL_PRIMARY_GLYPH else HomeDashboardTheme.Dp.CONTROL_GLYPH)
        drawIcon(canvas, glyph.res, box.centerX - size / 2f, box.centerY - size / 2f, size, color)
    }

    private fun heroTitleLayout(text: String, width: Int): StaticLayout {
        val key = "$text|$width|${heroTitle.textSize}"
        heroTitleLayout?.takeIf { heroTitleKey == key }?.let { return it }
        return StaticLayout.Builder.obtain(text, 0, text.length, heroTitle, width.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setMaxLines(2)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setLineSpacing(0f, 1.05f)
            .setIncludePad(false)
            .build()
            .also {
                heroTitleLayout = it
                heroTitleKey = key
            }
    }

    // ---------------------------------------------------------------------- Recently Sent

    private fun drawRecent(
        canvas: Canvas,
        layout: HomeDashboardLayout,
        content: HomeDashboardContent,
        state: State,
        thumbnails: Thumbnails
    ) {
        val pressed = state.pressed

        // Section title, with a chevron when it opens the full list.
        val title = layout.sectionTitle
        val headerPressed = pressed?.region == HomeRegion.RECENT_HEADER
        sectionTitle.textSize = layout.sp(HomeDashboardTheme.Dp.SECTION_TITLE)
        sectionTitle.color = if (headerPressed) look.accent else look.textSection
        if (title != null) canvas.drawText(context.getString(R.string.car_home_recent_from_phone), title.left, baselineIn(sectionTitle, title), sectionTitle)
        layout.recentHeader?.let { box ->
            val size = layout.dp(HomeDashboardTheme.Dp.SECTION_CHEVRON)
            drawIcon(canvas, Icon.CHEVRON.res, box.right - size, box.centerY - size / 2f, size, if (headerPressed) look.accent else look.textSecondary)
        }

        layout.queueHeader?.let { box ->
            drawQueuePill(canvas, box, layout, queueLink(content.queueTotal), pressed?.region == HomeRegion.QUEUE_HEADER)
        }
        layout.queueEmpty?.let { box -> drawQueueEmpty(canvas, box, layout) }

        content.recentlySent.forEachIndexed { index, item ->
            val box = layout.recentRows.getOrNull(index) ?: return@forEachIndexed
            val rowPressed = pressed?.region == HomeRegion.RECENT_ITEM && pressed.index == index
            drawRow(canvas, box, layout, item, rowPressed, thumbnails)
        }
        layout.emptyRecent?.let { box ->
            dashedRoundRect(canvas, box, rowRadius(layout), look.emptyOutline, layout)
            val iconSize = layout.dp(24f)
            val start = box.left + layout.dp(20f)
            drawIcon(canvas, Icon.SEND.res, start, box.centerY - iconSize / 2f, iconSize, look.textDisabled)
            meta.textSize = layout.sp(HomeDashboardTheme.Dp.ROW_TITLE)
            val textLeft = start + iconSize + layout.dp(14f)
            drawEllipsized(
                canvas, context.getString(R.string.car_home_nothing_sent), meta,
                textLeft, box.right - layout.dp(20f), box.top, box.height
            )
        }
    }

    /** "Queue · 2 items": the button's text, shared with the layout so its tap target fits it. */
    fun queueLink(count: Int): String =
        if (count > 0) context.resources.getQuantityString(R.plurals.car_home_queue_items, count, count)
        else context.getString(R.string.car_home_queue_empty)

    private fun drawQueuePill(canvas: Canvas, box: MenuBox, layout: HomeDashboardLayout, label: String, pressed: Boolean) {
        rect.set(box.left, box.top, box.right, box.bottom)
        fill.color = if (pressed) look.queuePillPressed else look.queuePill
        canvas.drawRoundRect(rect, box.height / 2f, box.height / 2f, fill)

        var x = box.left + layout.dp(HomeDashboardTheme.Dp.QUEUE_PILL_PADDING_START)
        val iconSize = layout.dp(HomeDashboardTheme.Dp.QUEUE_PILL_ICON)
        drawIcon(canvas, Icon.QUEUE.res, x, box.centerY - iconSize / 2f, iconSize, look.queuePillText)
        x += iconSize + layout.dp(HomeDashboardTheme.Dp.QUEUE_PILL_GAP)

        pillText.textSize = layout.sp(HomeDashboardTheme.Dp.SECTION_LINK)
        pillText.color = look.queuePillText
        canvas.drawText(label, x, baselineIn(pillText, box), pillText)

        val chevron = layout.dp(HomeDashboardTheme.Dp.QUEUE_PILL_CHEVRON)
        drawIcon(canvas, Icon.CHEVRON.res, box.right - layout.dp(HomeDashboardTheme.Dp.QUEUE_PILL_PADDING_END) - chevron,
            box.centerY - chevron / 2f, chevron, look.queuePillText)
    }

    /** The queue button's place when the queue is empty: an outline that says so, not a button. */
    private fun drawQueueEmpty(canvas: Canvas, box: MenuBox, layout: HomeDashboardLayout) {
        dashedRoundRect(canvas, box, box.height / 2f, look.emptyPillOutline, layout, width = 1f)
        var x = box.left + layout.dp(HomeDashboardTheme.Dp.QUEUE_PILL_PADDING_START)
        val iconSize = layout.dp(HomeDashboardTheme.Dp.QUEUE_PILL_ICON)
        drawIcon(canvas, Icon.QUEUE.res, x, box.centerY - iconSize / 2f, iconSize, look.textDisabled)
        x += iconSize + layout.dp(HomeDashboardTheme.Dp.QUEUE_PILL_GAP)
        pillText.textSize = layout.sp(HomeDashboardTheme.Dp.SECTION_LINK)
        pillText.color = look.textDisabled
        canvas.drawText(queueLink(0), x, baselineIn(pillText, box), pillText)
    }

    /** "Nothing playing yet" in the Now Playing slot, so the grid beside it never moves. */
    private fun drawEmptyHero(canvas: Canvas, box: MenuBox, layout: HomeDashboardLayout) {
        dashedRoundRect(canvas, box, heroRadius(layout), look.emptyOutline, layout)

        val pad = layout.dp(HomeDashboardTheme.Dp.EMPTY_PADDING)
        val gap = layout.dp(HomeDashboardTheme.Dp.EMPTY_GAP)
        val tile = layout.dp(HomeDashboardTheme.Dp.EMPTY_ICON)
        emptyTitle.textSize = layout.sp(HomeDashboardTheme.Dp.EMPTY_TITLE)
        meta.textSize = layout.sp(HomeDashboardTheme.Dp.EMPTY_HINT)
        val titleLine = lineHeight(emptyTitle)
        val hintLines = context.getString(R.string.car_home_nothing_playing_hint).split('\n')
        val hintLine = meta.textSize * 1.5f
        val block = tile + gap + titleLine + gap + hintLine * hintLines.size
        val left = box.left + pad
        val right = box.right - pad
        var y = box.centerY - block / 2f

        rect.set(left, y, left + tile, y + tile)
        fill.color = look.accentSoft
        val tileRadius = layout.dp(look.chipRadius(HomeDashboardTheme.Dp.EMPTY_ICON))
        canvas.drawRoundRect(rect, tileRadius, tileRadius, fill)
        val glyph = tile * 34f / 72f
        drawIcon(canvas, Icon.PHONE.res, left + (tile - glyph) / 2f, y + (tile - glyph) / 2f, glyph, look.accent)
        y += tile + gap

        drawEllipsized(canvas, context.getString(R.string.car_home_nothing_playing), emptyTitle, left, right, y, titleLine)
        y += titleLine + gap
        hintLines.forEach { line ->
            drawEllipsized(canvas, line, meta, left, right, y, hintLine)
            y += hintLine
        }
    }

    private fun dashedRoundRect(
        canvas: Canvas,
        box: MenuBox,
        radius: Float,
        color: Int,
        layout: HomeDashboardLayout,
        width: Float = HomeDashboardTheme.Dp.EMPTY_BORDER
    ) {
        if (dashUnit != layout.unit) {
            val dash = layout.dp(HomeDashboardTheme.Dp.EMPTY_DASH)
            dashed.pathEffect = DashPathEffect(floatArrayOf(dash, dash * 0.75f), 0f)
            dashUnit = layout.unit
        }
        dashed.color = color
        dashed.strokeWidth = width * layout.density
        rect.set(box.left, box.top, box.right, box.bottom)
        rect.inset(dashed.strokeWidth / 2f, dashed.strokeWidth / 2f)
        canvas.drawRoundRect(rect, radius, radius, dashed)
    }

    private enum class Icon(@DrawableRes val res: Int) {
        CHEVRON(R.drawable.ic_browser_chevron_right),
        GAUGE(R.drawable.ic_tile_gauge),
        QUEUE(R.drawable.ic_radio_list),
        PHONE(R.drawable.ic_menu_phone),
        SEND(R.drawable.ic_browser_forward)
    }

    private val icons = HashMap<Int, Drawable?>()

    /** One of the app's icons at ([left], [top]), [size] square, in [color]. */
    private fun drawIcon(canvas: Canvas, @DrawableRes res: Int, left: Float, top: Float, size: Float, color: Int) {
        val icon = icons.getOrPut(res) { ContextCompat.getDrawable(context, res)?.mutate() } ?: return
        icon.setTint(color)
        icon.setBounds(0, 0, size.roundToInt(), size.roundToInt())
        canvas.save()
        canvas.translate(left, top)
        icon.draw(canvas)
        canvas.restore()
    }

    private fun drawRow(
        canvas: Canvas,
        box: MenuBox,
        layout: HomeDashboardLayout,
        item: SentItem,
        pressed: Boolean,
        thumbnails: Thumbnails
    ) {
        card.drawBody(
            canvas, box, rowRadius(layout), look,
            if (pressed) HomeMenuCard.State.PRESSED else HomeMenuCard.State.NORMAL, layout.density
        )

        val icon = layout.dp(HomeDashboardTheme.Dp.ROW_ICON)
        val start = box.left + layout.dp(HomeDashboardTheme.Dp.ROW_PADDING_START)
        val tile = MenuBox(start, box.centerY - icon / 2f, start + icon, box.centerY + icon / 2f)
        val iconRadius = layout.dp(look.chipRadius(HomeDashboardTheme.Dp.ROW_ICON))
        // A real still when the source has one; the source's tinted glyph tile otherwise.
        val bitmap = thumbnails.bitmap(item.artwork.thumbnailUrl)
        if (bitmap != null) drawThumbnail(canvas, tile, iconRadius, item.artwork, thumbnails)
        else card.drawIconTile(canvas, tile, item.artwork.glyph, look.chip(item.artwork.accent), iconRadius, layout.density)

        title.textSize = layout.sp(HomeDashboardTheme.Dp.ROW_TITLE)
        meta.textSize = layout.sp(HomeDashboardTheme.Dp.ROW_META)
        val textLeft = tile.right + layout.dp(HomeDashboardTheme.Dp.ROW_TEXT_GAP)
        val textRight = box.right - layout.dp(HomeDashboardTheme.Dp.ROW_PADDING_END)
        if (textRight - textLeft < layout.dp(8f)) return
        val titleLine = lineHeight(title)
        val metaLine = lineHeight(meta)
        var y = box.centerY - (titleLine + metaLine) / 2f
        drawEllipsized(canvas, item.title, title, textLeft, textRight, y, titleLine)
        y += titleLine
        drawEllipsized(canvas, item.meta, meta, textLeft, textRight, y, metaLine)
    }

    // -------------------------------------------------------------------------- primitives

    /**
     * The thumbnail for [artwork], or the fallback panel when its source publishes no still and
     * when one is still downloading. A bitmap is centre-cropped so a 16:9 still never stretches.
     */
    private fun drawThumbnail(
        canvas: Canvas,
        box: MenuBox,
        radius: Float,
        artwork: Artwork,
        thumbnails: Thumbnails
    ) {
        rect.set(box.left, box.top, box.right, box.bottom)
        val bitmap = thumbnails.bitmap(artwork.thumbnailUrl)
        if (bitmap == null || bitmap.width <= 0 || bitmap.height <= 0) {
            artworkPaint.shader = artworkShader(artwork.accent, box)
            canvas.drawRoundRect(rect, radius, radius, artworkPaint)
            artworkPaint.shader = null
            val glyph = min(box.width, box.height) * 0.75f
            card.drawGlyph(
                canvas,
                MenuBox(box.centerX - glyph / 2f, box.centerY - glyph / 2f, box.centerX + glyph / 2f, box.centerY + glyph / 2f),
                artwork.glyph,
                look.hue(artwork.accent)
            )
            return
        }

        val scale = maxOf(box.width / bitmap.width, box.height / bitmap.height)
        val cropWidth = (box.width / scale).coerceAtMost(bitmap.width.toFloat())
        val cropHeight = (box.height / scale).coerceAtMost(bitmap.height.toFloat())
        source.set(
            ((bitmap.width - cropWidth) / 2f).roundToInt(),
            ((bitmap.height - cropHeight) / 2f).roundToInt(),
            ((bitmap.width + cropWidth) / 2f).roundToInt(),
            ((bitmap.height + cropHeight) / 2f).roundToInt()
        )
        canvas.save()
        path.reset()
        path.addRoundRect(rect, radius, radius, Path.Direction.CW)
        canvas.clipPath(path)
        canvas.drawBitmap(bitmap, source, rect, image)
        canvas.restore()
    }

    private fun drawScrollButton(canvas: Canvas, box: MenuBox, layout: HomeDashboardLayout, up: Boolean, enabled: Boolean) {
        val d = layout.density
        val radius = box.width / 2f
        fill.color = look.control
        canvas.drawCircle(box.centerX, box.centerY, radius, fill)

        val half = radius * 0.30f
        val rise = half * 0.55f * if (up) 1f else -1f
        chevron.reset()
        chevron.moveTo(box.centerX - half, box.centerY + rise)
        chevron.lineTo(box.centerX, box.centerY - rise)
        chevron.lineTo(box.centerX + half, box.centerY + rise)
        stroke.color = if (enabled) look.textPrimary
        else HomeDashboardTheme.withAlpha(look.textSecondary, 0.35f)
        stroke.strokeWidth = 3f * d
        canvas.drawPath(chevron, stroke)
    }

    // ------------------------------------------------------------------------------ helpers

    private fun lineHeight(paint: Paint): Float {
        val metrics = paint.fontMetrics
        return metrics.descent - metrics.ascent
    }

    private fun baselineIn(paint: Paint, box: MenuBox): Float {
        val metrics = paint.fontMetrics
        return box.top + (box.height - (metrics.descent - metrics.ascent)) / 2f - metrics.ascent
    }

    private fun drawEllipsized(
        canvas: Canvas,
        text: String,
        paint: TextPaint,
        left: Float,
        right: Float,
        top: Float,
        height: Float
    ) {
        if (text.isBlank() || right <= left) return
        val clipped = TextUtils.ellipsize(text, paint, right - left, TextUtils.TruncateAt.END)
        canvas.drawText(clipped, 0, clipped.length, left, baselineIn(paint, MenuBox(left, top, right, top + height)), paint)
    }

    /**
     * Fallback artwork ramp for [accent], cached by colour and box height.
     *
     * A [LinearGradient] cannot be resized, so one is kept per (accent, height) pair; the set is
     * bounded by the number of accents times the two or three thumbnail sizes a layout uses.
     */
    private fun artworkShader(accent: Int, box: MenuBox): LinearGradient {
        if (shaderSurface != look.surface) {
            shaders.clear()
            shaderSurface = look.surface
        }
        val hue = look.hue(accent)
        val key = ((hue.toLong() and 0xFFFFFFFFL) shl 20) or box.height.roundToInt().toLong()
        return shaders.getOrPut(key) {
            LinearGradient(
                0f, 0f, 0f, box.height,
                HomeDashboardTheme.mix(look.surface, hue, HomeDashboardTheme.ARTWORK_TINT_TOP),
                HomeDashboardTheme.mix(look.surface, hue, HomeDashboardTheme.ARTWORK_TINT_BOTTOM),
                Shader.TileMode.CLAMP
            )
        }.also {
            // The cached ramp is authored at the origin; move it onto this box.
            shaderMatrix.setTranslate(0f, box.top)
            it.setLocalMatrix(shaderMatrix)
        }
    }

    private val shaderMatrix = android.graphics.Matrix()

    private companion object {
        /** The tile for the cards the row beside the map has no room for. */
        val MORE = HomeMenuItem(null, HomeMenuGlyph.APPS, DesignTokens.Phone.ACCENT_SYSTEM)

        const val WORD_AUTO = "Auto"
        const val WORD_BRIDGE = "Bridge"

        /** How much rounder the Now Playing card is than the look's card radius. */
        const val HERO_EXTRA_RADIUS = 2f
        /** The compass in the header: its widest and narrowest, the point's own place, and what the status keeps. */
        private const val COMPASS_WIDTH = 300f
        private const val COMPASS_MIN_WIDTH = 180f
        private const val COMPASS_NAME = 48f
        private const val COMPASS_SPARE = 90f
        /** The narrowest column (dp of text) a reading on the strip gets before one is left out. */
        const val VEHICLE_COLUMN_MIN = 104f
        const val WHITE = 0xFFFFFFFF.toInt()
        const val TAG = "HomeDashboard"
    }
}
