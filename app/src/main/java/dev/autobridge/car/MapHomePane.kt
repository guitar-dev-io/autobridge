package dev.autobridge.car

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import dev.autobridge.R
import dev.autobridge.design.IconStyle
import dev.autobridge.navigation.NavInfo
import dev.autobridge.navigation.NavLane
import dev.autobridge.navigation.NavRect
import dev.autobridge.navigation.NavSettings
import dev.autobridge.navigation.NavStatus
import dev.autobridge.navigation.NavVariant
import dev.autobridge.navigation.NavWidgetRenderer
import dev.autobridge.navigation.NavWidgetTheme
import dev.autobridge.navigation.Navigation
import dev.autobridge.navigation.NavigationWidget
import dev.autobridge.navigation.route.LocationFeed
import dev.autobridge.navigation.route.MapPanelFeed
import dev.autobridge.navigation.route.NativeNavigation
import dev.autobridge.navigation.route.NativeTexts
import dev.autobridge.navigation.route.RouteSettings
import dev.autobridge.navigation.route.RouteStatus
import dev.autobridge.navigation.route.SessionPhase
import kotlin.math.max
import kotlin.math.min

/**
 * The map side of the map home: the picture of our own map ([dev.autobridge.navigation.route.MapPanelFeed]),
 * the next turn over its top corner with the one after it, when we arrive and how far it is in the
 * bottom corner, and the speed. Everything shown is known; what is not is left out.
 */
internal class MapHomePane(private val context: Context) {
    private val turns = NavWidgetRenderer(context)
    private val texts = NativeTexts(context)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val image = Paint(Paint.FILTER_BITMAP_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val path = Path()
    private val source = Rect()
    private val target = RectF()

    enum class Hit { TILT, OVERVIEW, FOLLOW }

    /** What was drawn last that can be tapped, in surface pixels. */
    private var buttons: List<Pair<MenuBox, Hit>> = emptyList()

    fun hit(x: Float, y: Float): Hit? =
        buttons.firstOrNull { (box, _) -> x >= box.left && x < box.right && y >= box.top && y < box.bottom }?.second

    fun forget() { buttons = emptyList() }

    fun draw(canvas: Canvas, layout: MapHomeLayout, look: HomeDashboardLook, density: Float, picture: Bitmap?, attribution: String, shown: MapPanelFeed.Shown) {
        val map = layout.map
        val whole = layout.picture
        val state = NativeNavigation.session.state.value
        val status = RouteStatus.line(context, texts, state, LocationFeed.fix.value)
        canvas.save()
        val round = look.palette.corners.card * density
        target.set(whole.left, whole.top, whole.right, whole.bottom)
        path.reset()
        path.addRoundRect(target, round, round, Path.Direction.CW)
        canvas.clipPath(path)
        if (picture != null) {
            drawPicture(canvas, whole, picture)
            drawAttribution(canvas, map, look, density, attribution)
        } else {
            fill.color = look.surface
            canvas.drawRect(whole.left, whole.top, whole.right, whole.bottom, fill)
            font(look, 18f * density * look.textScale, look.textSecondary)
            val shown = ellipsize(status ?: context.getString(R.string.car_map_home_loading), map.width * 0.8f)
            canvas.drawText(shown, map.centerX - text.measureText(shown) / 2f, map.centerY - (text.ascent() + text.descent()) / 2f, text)
        }

        val boxes = layout.overlay(density, look.textScale, nearTurn())
        val whole2d = shown.overview && picture != null
        val left = boxes.turn.left
        val gap = 8f * density
        val (chipTop, tripBox) = drawTripCards(canvas, boxes, look, density, turn = !whole2d, listOfNotNull(status.takeIf { picture != null }))
        val taps = ArrayList<Pair<MenuBox, Hit>>()
        if (whole2d) {
            if (state.guiding) drawFollow(canvas, (tripBox?.right ?: left) + gap, boxes, look, density)?.let { taps += it to Hit.FOLLOW }
        } else {
            if (state.guiding && picture != null) {
                val tilted = RouteSettings.current().perspective
                button(canvas, boxes.tilt, look, density)
                font(look, 20f * density, look.accent, bold = true)
                val label = if (tilted) "3D" else "2D"
                canvas.drawText(label, boxes.tilt.centerX - text.measureText(label) / 2f, boxes.tilt.centerY - (text.ascent() + text.descent()) / 2f, text)
                button(canvas, boxes.whole, look, density)
                drawRouteGlyph(canvas, boxes.whole, look.accent)
                taps += boxes.tilt to Hit.TILT
                taps += boxes.whole to Hit.OVERVIEW
                val compass = 22f * density
                val x = boxes.whole.right - compass
                // Left out where the turn card needs the width.
                if (RouteSettings.current().headingUp && x - compass >= boxes.turn.right + gap) {
                    drawCompass(canvas, x, boxes.turn.top + compass, shown.bearing, look, density)
                }
            }
            drawSpeedCard(canvas, boxes, chipTop, tripBox, boxes.whole.left - gap, look, density)
        }
        buttons = taps
        canvas.restore()
    }

    /**
     * The same cards for the live map that fills the screen, on [area]: small ones in the corners, so
     * that the map keeps the room. The host draws that map's buttons, down the right side. [right] has
     * the cards on that side, for a driver who sits there. [upright] is the width of a screen taller than wide.
     */
    fun drawOver(canvas: Canvas, area: MenuBox, look: HomeDashboardLook, density: Float, lines: List<String>, right: Boolean, upright: Float? = null) {
        val boxes = MapHomeLayout.over(area, density, look.textScale, nearTurn(), upright ?: area.width, upright != null, right)
        mirror = if (right) upright ?: (area.left + area.right) else null
        val (chipTop, tripBox) = drawTripCards(canvas, boxes, look, density, turn = true, lines)
        drawSpeedCard(canvas, boxes, chipTop, tripBox, boxes.low + boxes.tripWidth, look, density)
        mirror = null
    }

    private fun nearTurn(): Boolean {
        val navigation = Navigation.state.value
        return navigation.status == NavStatus.ACTIVE && MapHomeLayout.isNear(navigation.info?.nextDistance?.meters)
    }

    /** The turn with what follows it at the top, the trip at the bottom; where the next line may go, and the trip's box. */
    private fun drawTripCards(canvas: Canvas, boxes: MapHomeLayout.Overlay, look: HomeDashboardLook, density: Float, turn: Boolean, lines: List<String>): Pair<Float, MenuBox?> {
        val state = NativeNavigation.session.state.value
        val config = NavSettings.current()
        val navigation = Navigation.state.value
        val info = navigation.info
        val trip = Navigation.widgetsOn(config) && navigation.showsTrip
        val left = boxes.turn.left
        var chipTop = boxes.turn.top
        // With lanes to choose there is one thing to do, and it is not the turn after this one.
        val then = state.progress?.takeIf { nearTurn() && state.phase == SessionPhase.ACTIVE && !state.gpsLost && !it.offRoute && info?.lanes.isNullOrEmpty() }
            ?.then?.let { context.getString(R.string.route_then, texts.instruction(it.copy(exitSign = null))) }
        if (trip && turn) {
            val guiding = info != null && navigation.status == NavStatus.ACTIVE
            val sign = sign(NavigationWidget.theme(look), guiding)
            val lanes = info?.lanes.orEmpty()
            val next = then?.takeIf { lanes.isEmpty() }?.let { thenText(it, boxes.turn.width - 2 * FOOT_PAD * density, look, density) }
            // One board, as over a motorway: what follows is its darker foot, behind the turn itself.
            val road = if (guiding) road(boxes.turn, info!!, look, density) else null
            val added = (road?.added ?: 0) * (road?.size ?: 0f) * ROAD_LEADING
            val turnBox = boxes.turn.copy(bottom = boxes.turn.bottom + added)
            // Smaller while the turn is still far, so that the banner stays small over the road; smaller
            // too where a low screen would put the trip card on them.
            val laneRoom = boxes.bottom - TRIP_ROOM * density * look.textScale - turnBox.bottom
            val foot = when {
                lanes.isNotEmpty() -> min((if (nearTurn()) LANES_HEIGHT else FAR_LANES_HEIGHT) * density, max(LEAST_LANES_HEIGHT * density, laneRoom))
                next != null -> MapHomeLayout.thenHeight(next.lineCount, density, look.textScale)
                else -> 0f
            }
            if (foot > 0f) drawFoot(canvas, turnBox, foot, lanes, next, sign, look, density)
            if (road != null) drawManeuver(canvas, boxes.turn, turnBox, info!!, road, sign, look, density)
            else drawTurn(canvas, boxes.turn, sign, look, density)
            chipTop = boxes.chipTop + added + foot
        }
        val wide = if (trip) boxes.chipWidth else max(boxes.chipWidth, boxes.tripWidth)
        for (line in lines) {
            // A narrow, upright screen gets a second card rather than a cut-off figure.
            font(look, 16f * density * look.textScale, look.textPrimary)
            for (part in wrapParts(line, wide - 24f * density, text::measureText)) chipTop = drawChip(canvas, left, chipTop, wide, part, look, density)
        }

        val tripBox = if (trip && info != null) drawTrip(canvas, boxes.low, boxes.bottom, boxes.tripWidth, turns.tripTexts(info, config), look, density) else null
        return chipTop to tripBox
    }

    private fun drawSpeedCard(canvas: Canvas, boxes: MapHomeLayout.Overlay, chipTop: Float, tripBox: MenuBox?, right: Float, look: HomeDashboardLook, density: Float) {
        val config = NavSettings.current()
        val navigation = Navigation.state.value
        val left = boxes.low
        val gap = 8f * density
        val kmh = NavigationWidget.speedKmh()
        if (config.showSpeed) turns.speedTexts(kmh, config)?.let { speed ->
            val height = SPEED_HEIGHT * density
            val above = (tripBox?.top ?: boxes.bottom) - gap
            // Over the trip card; beside it where the map is too low for one more row.
            val over = above - height >= chipTop
            val x = if (over || tripBox == null) left else tripBox.right + gap
            val bottom = if (over) above else boxes.bottom
            val limit = navigation.info?.speedLimitKmh?.takeIf { navigation.status == NavStatus.ACTIVE }
            drawSpeed(canvas, x, bottom, right - x, speed, limit?.let { turns.speedTexts(it.toFloat(), config)?.first },
                turns.isOver(kmh, limit), look, density)
        }
    }

    /** The picture across the map, from its top left corner: see [MapHomeLayout.pictureSize]. */
    private fun drawPicture(canvas: Canvas, map: MenuBox, picture: Bitmap) {
        // Only enlarged when it was drawn for a smaller map, until the next one arrives.
        val scale = max(1f, max(map.width / picture.width, map.height / picture.height))
        source.set(0, 0, min(picture.width, (map.width / scale).toInt()), min(picture.height, (map.height / scale).toInt()))
        target.set(map.left, map.top, map.right, map.bottom)
        canvas.drawBitmap(picture, source, target, image)
    }

    /** Required by the OpenStreetMap and OpenMapTiles licences. */
    private fun drawAttribution(canvas: Canvas, map: MenuBox, look: HomeDashboardLook, density: Float, line: String) {
        font(look, 10f * density, look.textSecondary)
        val shown = ellipsize(line, map.width * 0.9f)
        val pad = 4f * density
        // Clear of the card's round corner.
        val right = map.right - look.palette.corners.card * density * 0.6f
        val left = right - text.measureText(shown) - 2 * pad
        fill.color = HomeDashboardTheme.withAlpha(look.background, 0.7f)
        canvas.drawRect(left, map.bottom - text.textSize - 1.5f * pad, right, map.bottom, fill)
        canvas.drawText(shown, left + pad, map.bottom - pad, text)
    }

    private fun drawTurn(canvas: Canvas, at: MenuBox, sign: NavWidgetTheme, look: HomeDashboardLook, density: Float) {
        val box = placed(at)
        // The renderer paints the page around its card; over a map only the card itself may show.
        val margin = CARD_MARGIN * density
        val radius = look.palette.corners.card * density
        target.set(box.left, box.top, box.right, box.bottom)
        canvas.save()
        path.reset()
        path.addRoundRect(target, radius, radius, Path.Direction.CW)
        canvas.clipPath(path)
        // Arrival and what is left have a card of their own here.
        turns.draw(
            canvas,
            NavRect(
                (box.left - margin).toInt(), (box.top - margin).toInt(),
                (box.width + 2 * margin).toInt() + 1, (box.height + 2 * margin).toInt() + 1
            ),
            Navigation.state.value.let { it.copy(info = it.info?.copy(lanes = emptyList())) }, NavSettings.current().copy(showEta = false, showRemaining = false),
            sign, density, NavVariant.DUO
        )
        canvas.restore()
    }

    /** The road's name over its rows, [size] high: beside the arrow, or [below] it across the banner. */
    private class Road(val lines: List<String>, val below: Boolean, val size: Float) {
        /** The rows the banner grows by; beside the arrow, one row has room already. */
        val added = if (below) lines.size else max(0, lines.size - 1)
    }

    private fun arrowSize(box: MenuBox, density: Float): Float =
        min(box.height - 2 * TURN_PAD * density, box.width * 0.36f)

    /**
     * The exit and the road to turn into, over up to two rows. Where two beside the arrow would cut the
     * name, as in a narrow pane, the rows go under the arrow and have the banner's whole width. A name
     * still too long is written a little smaller, then without a sign's second place, and last over three
     * small rows, which take no more height than two large ones: it is never cut.
     */
    private fun road(at: MenuBox, info: NavInfo, look: HomeDashboardLook, density: Float): Road {
        val roundabout = info.roundaboutExit?.let { context.getString(dev.autobridge.common.R.string.nav_roundabout_exit, it) }
        // An exit with nowhere named says its side alone, not the whole instruction again.
        val road = info.roadName ?: info.instruction.takeIf { info.exitLabel == null }
        fun joined(last: String?) = listOfNotNull(roundabout, info.exitLabel, last).joinToString("  \u00b7  ")
        val name = joined(road)
        val large = at.height * MapHomeLayout.ROAD_SIZE
        if (name.isEmpty()) return Road(emptyList(), below = false, large)
        val pad = TURN_PAD * density
        val beside = at.width - arrowSize(at, density) - 3 * pad
        val across = at.width - 2 * pad
        fun fits(lines: List<String>, width: Float) = lines.all { text.measureText(it) <= width }
        val shorter = joined(road?.substringBefore(" / "))
        for (value in listOf(name, shorter).distinct()) for (scale in ROAD_SCALES) {
            font(look, large * scale, look.textPrimary)
            val lines = rowsOf(value, beside, 2)
            if (fits(lines, beside)) return Road(lines, below = false, large * scale)
            val under = rowsOf(value, across, 2)
            if (fits(under, across)) return Road(under, below = true, large * scale)
        }
        var size = large * SMALL_ROAD
        while (true) {
            font(look, size, look.textPrimary)
            val lines = rowsOf(shorter, across, 3)
            if (size <= density || fits(lines, across)) return Road(lines, below = true, size)
            size *= 0.94f
        }
    }

    /** [value] broken between words into at most [rows] rows of [width]; the last one takes what is left. */
    private fun rowsOf(value: String, width: Float, rows: Int): List<String> {
        if (rows <= 1 || text.measureText(value) <= width) return listOf(value)
        val layout = StaticLayout.Builder.obtain(value, 0, value.length, TextPaint(text), max(0f, width).toInt()).build()
        val cut = layout.getLineEnd(0)
        val rest = value.substring(cut).trim()
        val first = value.substring(0, cut).trim()
        return if (rest.isEmpty()) listOf(first) else listOf(first) + rowsOf(rest, width, rows - 1)
    }

    /**
     * The turn to take: its arrow, how far it is and the road, with little room around them. The figures
     * follow the height of [at], so the large banner near the turn has large ones; [grown] is [at] with
     * the rows the road's name needs.
     */
    private fun drawManeuver(canvas: Canvas, at: MenuBox, grown: MenuBox, info: NavInfo, road: Road, sign: NavWidgetTheme, look: HomeDashboardLook, density: Float) {
        val box = placed(grown)
        val round = look.palette.corners.card * density
        target.set(box.left, box.top, box.right, box.bottom)
        fill.color = sign.palette.cardFill
        canvas.drawRoundRect(target, round, round, fill)
        val pad = TURN_PAD * density
        val arrow = arrowSize(at, density)
        // With the road underneath, the arrow and distance keep to the banner's first height.
        val middle = if (road.below) box.top + at.height / 2f else box.centerY
        turns.drawArrow(canvas, RectF(box.left + pad, middle - arrow / 2f, box.left + pad + arrow, middle + arrow / 2f), info, sign)
        val left = box.left + arrow + 2 * pad
        val room = box.right - pad - left
        val distance = info.nextDistance?.let { turns.distanceText(it, NavSettings.current()) }
        val large = at.height * MapHomeLayout.DISTANCE_SIZE
        val row = road.size * ROAD_LEADING
        // Beside the arrow, the distance and the road are one block in the middle.
        val beside = if (road.below) 0 else road.lines.size
        var y = middle - ((if (distance != null) large * 1.15f else 0f) + beside * row) / 2f
        if (distance != null) {
            font(look, large, sign.palette.text, bold = true)
            text.textSize = large * min(1f, room / text.measureText(distance))
            canvas.drawText(distance, left, y + large * 0.575f - (text.ascent() + text.descent()) / 2f, text)
            y += large * 1.15f
        }
        font(look, road.size, sign.palette.text)
        val x = if (road.below) box.left + pad else left
        if (road.below) y = box.top + at.height - pad
        for (line in road.lines) {
            canvas.drawText(ellipsize(line, box.right - pad - x), x, y + row / 2f - (text.ascent() + text.descent()) / 2f, text)
            y += row
        }
    }

    /** Left plus right of the area whose cards go to its other side; boxes stay as laid out until drawn. */
    private var mirror: Float? = null

    private fun placed(box: MenuBox): MenuBox = mirror?.let { box.copy(left = it - box.right, right = it - box.left) } ?: box

    /** One line on a card as wide as it needs; returns where the next one may start. */
    private fun drawChip(canvas: Canvas, from: Float, top: Float, maxWidth: Float, line: String, look: HomeDashboardLook, density: Float): Float {
        val pad = 12f * density
        font(look, 16f * density * look.textScale, look.textPrimary)
        val shown = ellipsize(line, maxWidth - 2 * pad)
        val height = text.descent() - text.ascent() + pad
        val box = placed(MenuBox(from, top, from + text.measureText(shown) + 2 * pad, top + height))
        card(canvas, box.left, box.top, box.right, box.bottom, look, density)
        canvas.drawText(shown, box.left + pad, top + pad / 2f - text.ascent(), text)
        return top + height + pad / 2f
    }

    /** The turn is the one card in the theme's strong colour, so it is found at a glance on a pale map. */
    private fun sign(theme: NavWidgetTheme, guiding: Boolean): NavWidgetTheme {
        if (!guiding) return theme
        val p = theme.palette
        // A dark theme's accent is a pale one: a board of it would glare at night, so there it is deepened.
        val board = if (p.isLight) p.accent else HomeDashboardTheme.mix(p.accent, p.background, 0.55f)
        val ink = if (p.isLight) p.onAccent else p.text
        return theme.copy(iconStyle = IconStyle.MONO, palette = p.copy(
            background = board, cardFill = board, cardEdge = board, text = ink, accent = ink, onAccent = board,
            textSecondary = HomeDashboardTheme.withAlpha(ink, 0.85f), raised = HomeDashboardTheme.withAlpha(ink, 0.14f)
        ))
    }

    /** The "then" line in [width], over a second row where one is not enough for the road's name. */
    private fun thenText(line: String, width: Float, look: HomeDashboardLook, density: Float): StaticLayout {
        font(look, 17f * density * look.textScale, if (look.palette.isLight) look.palette.onAccent else look.palette.text)
        return StaticLayout.Builder.obtain(line, 0, line.length, TextPaint(text), max(0f, width).toInt())
            .setMaxLines(MapHomeLayout.THEN_ROWS)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setIncludePad(false)
            .build()
    }

    /** Under [turn], showing below it by [height]: the lanes to choose from, or else the turn [then]. */
    private fun drawFoot(canvas: Canvas, turn: MenuBox, height: Float, lanes: List<NavLane>, then: StaticLayout?, sign: NavWidgetTheme, look: HomeDashboardLook, density: Float) {
        val box = placed(turn)
        val round = look.palette.corners.card * density
        val pad = FOOT_PAD * density
        target.set(box.left, box.top + round, box.right, box.bottom + height)
        fill.color = HomeDashboardTheme.mix(sign.palette.cardFill, if (look.palette.isLight) Color.BLACK else look.palette.background, 0.35f)
        canvas.drawRoundRect(target, round, round, fill)
        if (lanes.isNotEmpty()) {
            turns.drawLanes(canvas, RectF(box.left + pad, box.bottom + 6f * density, box.right - pad, box.bottom + height - 6f * density),
                lanes, sign, density)
        } else if (then != null) {
            canvas.save()
            canvas.translate(box.left + pad, box.bottom + (height - then.height) / 2f)
            then.draw(canvas)
            canvas.restore()
        }
    }

    private fun button(canvas: Canvas, box: MenuBox, look: HomeDashboardLook, density: Float) =
        card(canvas, box.left, box.top, box.right, box.bottom, look, density)

    /** A way with its two ends: the whole route. */
    private fun drawRouteGlyph(canvas: Canvas, box: MenuBox, color: Int) {
        val r = box.width * 0.22f
        edge.color = color
        edge.strokeWidth = r * 0.24f
        path.reset()
        path.moveTo(box.centerX - r * 0.8f, box.centerY + r * 0.8f)
        path.cubicTo(box.centerX + r * 0.9f, box.centerY + r * 0.5f, box.centerX - r * 0.9f, box.centerY - r * 0.5f, box.centerX + r * 0.8f, box.centerY - r * 0.8f)
        canvas.drawPath(path, edge)
        fill.color = color
        canvas.drawCircle(box.centerX - r * 0.8f, box.centerY + r * 0.8f, r * 0.32f, fill)
        canvas.drawCircle(box.centerX + r * 0.8f, box.centerY - r * 0.8f, r * 0.32f, fill)
    }

    /** Which way is north on a map that turns with the car. */
    private fun drawCompass(canvas: Canvas, x: Float, y: Float, bearing: Float, look: HomeDashboardLook, density: Float) {
        val size = 22f * density
        card(canvas, x - size, y - size, x + size, y + size, look, density, radius = size)
        canvas.save()
        canvas.rotate(-bearing, x, y)
        path.reset()
        path.moveTo(x, y - size * 0.94f)
        path.lineTo(x - size * 0.26f, y - size * 0.5f)
        path.lineTo(x + size * 0.26f, y - size * 0.5f)
        path.close()
        fill.color = look.palette.danger
        canvas.drawPath(path, fill)
        canvas.restore()
        // The letter stays upright; the needle goes round it.
        font(look, 14f * density, look.textPrimary, bold = true)
        canvas.drawText("N", x - text.measureText("N") / 2f, y - (text.ascent() + text.descent()) / 2f, text)
    }

    /** "Back to guidance", beside the trip card or, with no room there, above it. */
    private fun drawFollow(canvas: Canvas, beside: Float, boxes: MapHomeLayout.Overlay, look: HomeDashboardLook, density: Float): MenuBox? {
        val pad = 18f * density
        val height = 60f * density
        val label = context.getString(R.string.route_follow)
        font(look, 19f * density * look.textScale, look.palette.onAccent, bold = true)
        val width = text.measureText(label) + 2 * pad
        val fits = beside + width <= boxes.whole.right
        val left = if (fits) beside else boxes.whole.right - width
        val bottom = if (fits) boxes.bottom else boxes.whole.top
        val box = MenuBox(left, bottom - height, left + width, bottom)
        target.set(box.left, box.top, box.right, box.bottom)
        fill.color = look.accent
        canvas.drawRoundRect(target, 14f * density, 14f * density, fill)
        canvas.drawText(label, box.left + pad, box.centerY - (text.ascent() + text.descent()) / 2f, text)
        return box
    }

    /** "ETA 23:12" over "13 h 24 min · 824 km". */
    private fun drawTrip(canvas: Canvas, left: Float, bottom: Float, maxWidth: Float, parts: List<String>, look: HomeDashboardLook, density: Float): MenuBox? {
        if (parts.isEmpty()) return null
        val pad = 14f * density
        val room = maxWidth - 2 * pad
        val large = 24f * density * look.textScale
        val small = 18f * density * look.textScale
        font(look, large, look.textPrimary, bold = true)
        val first = ellipsize(parts.first(), room)
        val firstWidth = text.measureText(first)
        val firstHeight = text.descent() - text.ascent()
        val firstAscent = text.ascent()
        font(look, small, look.textSecondary)
        val rest = ellipsize(parts.drop(1).joinToString("  \u00b7  "), room)
        val restHeight = if (rest.isEmpty()) 0f else text.descent() - text.ascent()
        val top = bottom - firstHeight - restHeight - pad
        val box = MenuBox(left, top, left + max(firstWidth, text.measureText(rest)) + 2 * pad, bottom)
        val shown = placed(box)
        card(canvas, shown.left, shown.top, shown.right, shown.bottom, look, density)
        if (rest.isNotEmpty()) canvas.drawText(rest, shown.left + pad, bottom - pad / 2f - text.descent(), text)
        font(look, large, look.textPrimary, bold = true)
        canvas.drawText(first, shown.left + pad, top + pad / 2f - firstAscent, text)
        return box
    }

    /** "60 km/h" and the posted limit, shrunk together where [room] is short. */
    private fun drawSpeed(
        canvas: Canvas, left: Float, bottom: Float, room: Float, speed: Pair<String, String>, limit: String?, over: Boolean,
        look: HomeDashboardLook, density: Float
    ) {
        val figures = if (over) look.palette.danger else look.textPrimary
        fun width(d: Float): Float {
            font(look, 30f * d, figures, bold = true)
            var w = text.measureText(speed.first)
            font(look, 15f * d, look.textSecondary)
            w += text.measureText(speed.second) + 6f * d
            return w + 28f * d + if (limit != null) 52f * d else 0f
        }
        val d = density * min(1f, room / width(density)).coerceAtLeast(0.6f)
        val box = placed(MenuBox(left, bottom - SPEED_HEIGHT * d, left + width(d), bottom))
        card(canvas, box.left, box.top, box.right, box.bottom, look, density)
        font(look, 30f * d, figures, bold = true)
        val base = box.centerY - (text.ascent() + text.descent()) / 2f
        val x = box.left + 14f * d
        canvas.drawText(speed.first, x, base, text)
        val next = x + text.measureText(speed.first) + 6f * d
        font(look, 15f * d, look.textSecondary)
        canvas.drawText(speed.second, next, base, text)
        if (limit != null) turns.drawLimit(canvas, box.right - 28f * d, box.centerY, 23f * d, limit, NavigationWidget.theme(look))
    }

    /** Opaque whatever the card style: an outlined or glass card would let the map through its text. */
    private fun card(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, look: HomeDashboardLook, density: Float, radius: Float = 14f * density) {
        target.set(left, top, right, bottom)
        val round = min(radius, target.height() / 2f)
        fill.color = look.background
        canvas.drawRoundRect(target, round, round, fill)
        fill.color = look.card
        canvas.drawRoundRect(target, round, round, fill)
        if (look.hasCardEdge) {
            edge.color = look.cardEdge
            edge.strokeWidth = density
            canvas.drawRoundRect(target, round, round, edge)
        }
    }

    private fun font(look: HomeDashboardLook, size: Float, color: Int, bold: Boolean = false) {
        val theme = NavigationWidget.theme(look)
        text.typeface = if (bold) theme.bold else theme.regular
        text.textSize = size
        text.color = color
    }

    private fun ellipsize(value: String, width: Float): String =
        TextUtils.ellipsize(value, text, max(0f, width), TextUtils.TruncateAt.END).toString()

    private companion object {
        /** The margin [NavWidgetRenderer] keeps around its card, in dp. */
        const val CARD_MARGIN = 6f
        const val SPEED_HEIGHT = 54f
        const val LANES_HEIGHT = 56f
        const val FAR_LANES_HEIGHT = 44f
        const val LEAST_LANES_HEIGHT = 34f
        /** About what the trip card takes at the bottom. */
        const val TRIP_ROOM = 64f
        /** The road's row over its letters' size, as [MapHomeLayout.ROAD_LINE] has it. */
        const val ROAD_LEADING = MapHomeLayout.ROAD_LINE / MapHomeLayout.ROAD_SIZE
        val ROAD_SCALES = listOf(1f, 0.9f, 0.8f)
        /** Three rows of this size are as high as two full ones. */
        const val SMALL_ROAD = 2f / 3f
        const val FOOT_PAD = 14f
        const val TURN_PAD = 8f
    }
}

/** [line] in as few lines of [room] as it takes, broken only between its " \u00b7 " parts. */
internal fun wrapParts(line: String, room: Float, measure: (String) -> Float): List<String> =
    line.split(PART_BREAK).fold(emptyList()) { rows, part ->
        val longer = rows.lastOrNull()?.let { it + PART_BREAK + part }
        if (longer != null && measure(longer) <= room) rows.dropLast(1) + longer else rows + part
    }

private const val PART_BREAK = " \u00b7 "
