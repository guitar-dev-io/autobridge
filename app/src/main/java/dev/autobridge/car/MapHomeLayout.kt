package dev.autobridge.car

import kotlin.math.max
import kotlin.math.min

/**
 * Where the map home puts its map, and what is laid over the map. Pure maths, in surface pixels.
 *
 * The map takes [MAP_SHARE] of the width on the left and the home's own column
 * ([HomeDashboardLayout], `besideMap`) the rest; a surface taller than it is wide has the map above
 * instead. A surface with no room for both keeps the ordinary home.
 *
 * [picture] is the map: a card with the same margin all round as the column beside it. It uses the
 * band the host keeps for its buttons, which only ever cover the column; [map] is the part level with
 * the column's cards, where everything laid over the map goes.
 */
internal data class MapHomeLayout(val map: MenuBox, val home: MenuBox, val picture: MenuBox = map) {

    /** Boxes over the map: the turn card at the top, the trip and the speed in the bottom corners. */
    data class Overlay(val turn: MenuBox, val chipTop: Float, val chipWidth: Float, val tripWidth: Float, val bottom: Float,
        /** The map's own two buttons, at the right above the credit line. */
        val tilt: MenuBox, val whole: MenuBox,
        /** Where the trip and the speed start; under the turn, except on an upright screen. */
        val low: Float = turn.left) {

        /**
         * For an upright screen [width] wide: the host's buttons stand in its lower corners only, so the
         * turn goes in the top corner, and just the cards at the bottom keep to [area]. With [right] the
         * caller mirrors the result, so it is laid out from the other edge.
         */
        fun upright(width: Float, area: MenuBox, density: Float, right: Boolean): Overlay {
            val pad = PAD * density
            return copy(turn = turn.copy(left = pad, right = pad + turn.width),
                low = pad + if (right) width - area.right else area.left)
        }
    }

    /**
     * [textScale] is the look's: larger text gets larger cards, up to what the map can spare. The turn
     * banner is compact in the top corner and grows once the turn is [near]; see [bannerWidth].
     */
    fun overlay(density: Float, textScale: Float, near: Boolean = false, across: Float = map.width, upright: Boolean = false): Overlay {
        val pad = PAD * density
        val scale = textScale.coerceIn(1f, 1.3f)
        val width = min(TURN_WIDTH * density * scale, map.width - 2 * pad)
        val height = min((if (near) NEAR_HEIGHT else FAR_HEIGHT) * density * scale, map.height * TURN_MAX_SHARE)
        val banner = bannerWidth(across, density, textScale, near, upright)
        val turn = MenuBox(map.left + pad, map.top + pad, map.left + pad + banner, map.top + pad + height)
        val button = BUTTON * density
        val right = map.right - pad
        val low = map.bottom - pad - CREDIT * density
        val whole = MenuBox(right - button, low - button, right, low)
        return Overlay(
            turn, turn.bottom + pad / 2f, width, map.width * TRIP_MAX_SHARE, low,
            whole.copy(top = whole.top - pad - button, bottom = whole.top - pad), whole
        )
    }

    companion object {
        const val MAP_SHARE = 0.6f
        /** The least each side needs, in dp, to be worth showing next to the other. */
        const val HOME_MIN_WIDTH = 290f
        const val MAP_MIN_WIDTH = 320f
        const val MIN_HEIGHT = 220f

        private const val PAD = 10f
        private const val TURN_WIDTH = 340f
        private const val FAR_HEIGHT = 80f
        private const val NEAR_HEIGHT = 104f
        private const val FAR_SHARE = 0.46f
        private const val NEAR_SHARE = 0.56f
        private const val FAR_WIDTH = 340f
        private const val NEAR_WIDTH = 400f
        /** Narrower than this the distance and the road can no longer be read. */
        private const val BANNER_MIN_WIDTH = 200f
        /** Half the route line and its edge, which the banner leaves showing. */
        private const val ROUTE_CLEAR = 12f
        /** What the "then" line adds under the banner, and what its second row adds to that. */
        private const val THEN_HEIGHT = 38f
        private const val THEN_ROW = 22f
        const val THEN_ROWS = 2

        /** The banner's distance and road, as shares of its height before any row is added. */
        const val DISTANCE_SIZE = 0.44f
        const val ROAD_SIZE = 0.22f
        const val ROAD_LINE = ROAD_SIZE * 1.4f
        const val ROAD_ROWS = 2
        /** From here on the turn is the thing to look at: the large banner, and what follows it. */
        const val NEAR_METERS = 500.0
        /** Cards on the live map keep their full size on an area at least this large, in dp. */
        private const val ROOMY = 400f
        private const val SMALLEST = 0.75f

        /** The foot under the banner that holds the "then" line over [rows] rows. */
        fun thenHeight(rows: Int, density: Float, textScale: Float): Float =
            (THEN_HEIGHT + (rows.coerceIn(1, THEN_ROWS) - 1) * THEN_ROW) * density * textScale

        /** What [rows] more rows of the road's name add to a banner [turnHeight] high. */
        fun roadHeight(rows: Int, turnHeight: Float): Float = rows.coerceIn(0, ROAD_ROWS) * ROAD_LINE * turnHeight

        fun isNear(metersToTurn: Double?): Boolean = metersToTurn != null && metersToTurn <= NEAR_METERS

        /**
         * A share of [across], so that the road ahead stays in sight beside it. On an [upright] screen the
         * route runs up the middle, and the banner stops short of it while it can still be read.
         */
        fun bannerWidth(across: Float, density: Float, textScale: Float, near: Boolean, upright: Boolean): Float {
            val scale = textScale.coerceIn(1f, 1.3f)
            var width = min(across * if (near) NEAR_SHARE else FAR_SHARE, (if (near) NEAR_WIDTH else FAR_WIDTH) * density * scale)
            if (upright) width = min(width, across / 2f - (PAD + ROUTE_CLEAR) * density)
            return min(max(width, BANNER_MIN_WIDTH * density), across - 2 * PAD * density)
        }

        /** How much smaller the live map's cards are drawn on a small area, such as a split screen's pane. */
        fun fit(widthDp: Float, heightDp: Float): Float = (min(widthDp, heightDp) / ROOMY).coerceIn(SMALLEST, 1f)

        /**
         * The cards over the live map that fills the screen, whose free part is [area]. [upright] is a
         * screen [surfaceWidth] wide and taller than that; with [right] the result is still to be mirrored.
         */
        fun over(area: MenuBox, density: Float, textScale: Float, near: Boolean, surfaceWidth: Float, upright: Boolean, right: Boolean): Overlay {
            val boxes = MapHomeLayout(area, area).overlay(density, textScale, near, if (upright) surfaceWidth else area.width, upright)
            val placed = if (upright) boxes.upright(surfaceWidth, area, density, right) else boxes
            // No buttons of our own to keep clear of here, so the trip may take the whole width.
            return placed.copy(tripWidth = area.width - PAD * density)
        }

        /**
         * Where the camera's room has to start so that the vehicle and the road ahead are below the large
         * banner, or null where the banner stands beside them. [vehicleX] is the vehicle, unmirrored.
         * Room is kept for the longest road name and "then" line, so that the map does not move with them.
         */
        fun clearBelow(over: Overlay, density: Float, textScale: Float, vehicleX: Float): Float? =
            if (over.turn.right + ROUTE_CLEAR * density <= vehicleX) null
            else over.turn.bottom + roadHeight(ROAD_ROWS, over.turn.height) + thenHeight(THEN_ROWS, density, textScale) + PAD * density
        private const val TURN_MAX_SHARE = 0.36f
        private const val TRIP_MAX_SHARE = 0.6f
        private const val BUTTON = 60f
        private const val CREDIT = 10f

        /** Null when [safe] cannot hold both. [surface] is the whole of what can be drawn on. */
        fun of(safe: MenuBox, density: Float, surface: MenuBox = safe): MapHomeLayout? {
            val edge = HomeDashboardTheme.Dp.BESIDE_EDGE * density
            if (safe.height > safe.width) {
                val home = max(safe.height * (1f - MAP_SHARE), MIN_HEIGHT * density)
                val split = safe.bottom - home
                if (safe.width < HOME_MIN_WIDTH * density || split - safe.top < MIN_HEIGHT * density) return null
                return MapHomeLayout(
                    MenuBox(safe.left + edge, safe.top, safe.right - edge, split), safe.copy(top = split),
                    MenuBox(safe.left + edge, surface.top + edge, safe.right - edge, split)
                )
            }
            val home = max(safe.width * (1f - MAP_SHARE), HOME_MIN_WIDTH * density)
            val split = safe.right - home
            if (safe.height < MIN_HEIGHT * density || split - safe.left < MAP_MIN_WIDTH * density) return null
            return MapHomeLayout(
                MenuBox(safe.left + edge, safe.top, split, safe.bottom - edge), safe.copy(left = split),
                MenuBox(safe.left + edge, surface.top + edge, split, safe.bottom - edge)
            )
        }

        /**
         * The size of picture to ask for. The vehicle is in the middle of it, but while guiding it
         * belongs lower down and to the right, with the road ahead above it and clear of the turn
         * card: a larger picture is drawn from its top left corner and the rest is left off.
         */
        fun pictureSize(shown: MenuBox, guiding: Boolean): Pair<Int, Int> =
            if (guiding) (shown.width * ASIDE).toInt() to (shown.height * AHEAD).toInt()
            else shown.width.toInt() to shown.height.toInt()

        private const val AHEAD = 1.36f
        private const val ASIDE = 1.24f
    }
}
