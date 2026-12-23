package dev.autobridge.design

/**
 * The colours an Adaptive Expressive preset brings for one brightness. The original presets have
 * none: they keep their four dark surfaces ([ThemePreset.background] and so on) and the shared
 * light set, exactly as [ThemeResolver] has always resolved them.
 */
class PresetScheme internal constructor(
    val background: Long,
    val surface: Long,
    val raised: Long,
    /** Fill of an icon chip drawn in the preset's own accent. */
    val iconFill: Long,
    val text: Long,
    val textSecondary: Long,
    val textTertiary: Long,
    val hairline: Long,
    /** The unfilled part of a dial or a progress bar. */
    val track: Long,
    /** The one leading card of a page: the connection on the phone's Home, Now Playing in the car. */
    val hero: Long
)

/**
 * How a preset draws, beyond its colours. [BASE] is what every screen drew before presets had a
 * style, so the original presets look the same as they did.
 *
 * Only drawing: nothing here moves a control, changes a hit area or turns a feature on or off.
 */
data class PresetStyle(
    /** An elevated card gets a hairline edge. */
    val edgedCards: Boolean = false,
    /** Tinted and colourful icon chips are the card's colour with a hairline edge. */
    val outlinedChips: Boolean = false,
    /** A small slanted accent mark in the leading card's top right corner. */
    val cornerAccent: Boolean = false,
    /** Dial thickness, relative to the original dial. */
    val arcScale: Float = 1f,
    /** Dial ends are cut square instead of rounded. */
    val buttArc: Boolean = false,
    /** Scale marks along the dial. */
    val arcTicks: Boolean = false,
    /** Length of a page or state transition on the phone. The car never animates. */
    val motionMs: Int = 200
) {
    companion object {
        val BASE = PresetStyle()
    }
}
