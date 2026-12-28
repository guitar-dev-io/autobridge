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
         * turn goes across the top, and just the cards at the bottom keep to [area]. With [right] the
         * caller mirrors the result, so it is laid out from the other edge.
         */
        fun upright(width: Float, area: MenuBox, density: Float, right: Boolean): Overlay {
            val pad = PAD * density
            val wide = min(width - 2 * pad, BANNER_WIDTH * density)
            val left = (width - wide) / 2f
            return copy(turn = turn.copy(left = left, right = left + wide), chipWidth = wide,
                low = pad + if (right) width - area.right else area.left)
        }
    }

    /** [textScale] is the look's: larger text gets larger cards, up to what the map can spare. */
    fun overlay(density: Float, textScale: Float): Overlay {
        val pad = PAD * density
        val scale = textScale.coerceIn(1f, 1.3f)
        val width = min(TURN_WIDTH * density * scale, map.width - 2 * pad)
        val height = min(TURN_HEIGHT * density * scale, map.height * TURN_MAX_SHARE)
        val turn = MenuBox(map.left + pad, map.top + pad, map.left + pad + width, map.top + pad + height)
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
        private const val BANNER_WIDTH = 620f
        private const val TURN_HEIGHT = 112f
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
