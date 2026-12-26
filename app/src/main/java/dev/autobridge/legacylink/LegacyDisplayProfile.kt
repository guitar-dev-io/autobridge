package dev.autobridge.legacylink

/**
 * What a kind of legacy screen is expected to be able to do. A profile is a set of starting values
 * for a class of hardware, never a claim about a particular car: nothing here has been verified on
 * a head unit, and [verified] stays false until someone does (docs: LEGACYLINK_COMPATIBILITY.md).
 *
 * [width]/[height] 0 means "whatever the connected display reports".
 */
enum class LegacyDisplayProfile(
    val width: Int,
    val height: Int,
    val expectsHidInput: Boolean,
    val experimental: Boolean,
    val verified: Boolean = false,
) {
    GENERIC_HDMI(0, 0, expectsHidInput = false, experimental = false),
    GENERIC_HDMI_HID(0, 0, expectsHidInput = true, experimental = true),
    /** Older Honda units with Panasonic SmartAppCar. 800x480 is an assumption to start from. */
    HONDA_LEGACY(800, 480, expectsHidInput = true, experimental = true),
    WIRELESS_DISPLAY(0, 0, expectsHidInput = false, experimental = true),
    SIMULATOR(0, 0, expectsHidInput = true, experimental = false),
}

/** A picture size in pixels. */
data class LegacySize(val width: Int, val height: Int) {
    val valid: Boolean get() = width in MIN..MAX && height in MIN..MAX
    override fun toString() = "${width}x$height"

    companion object {
        const val MIN = 240
        const val MAX = 4096

        /** The sizes offered for testing, besides "as the display reports" and a typed one. */
        val PRESETS = listOf(
            LegacySize(640, 480), LegacySize(800, 480), LegacySize(1024, 600),
            LegacySize(1280, 720), LegacySize(1920, 720),
        )

        /** "800x480", "800×480" or "800 x 480"; null when it is not a usable size. */
        fun parse(text: String?): LegacySize? {
            val parts = text?.lowercase()?.replace('×', 'x')?.split('x')?.map { it.trim().toIntOrNull() } ?: return null
            if (parts.size != 2) return null
            return LegacySize(parts[0] ?: return null, parts[1] ?: return null).takeIf { it.valid }
        }
    }
}
