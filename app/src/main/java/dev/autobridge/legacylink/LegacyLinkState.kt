package dev.autobridge.legacylink

import dev.autobridge.display.RearDisplays

/**
 * How the phone reaches the car screen.
 *
 * [ANDROID_AUTO] is the existing route and LegacyLink does nothing in it. Wired or wireless is not
 * a separate choice here because it is not the app's to make: Android Auto and the head unit pick
 * the transport, and the Car App Library does not tell an app which one is in use.
 */
enum class ConnectionMode(val usesExternalDisplay: Boolean, val experimental: Boolean) {
    ANDROID_AUTO(false, false),
    LEGACY_HDMI(true, false),
    LEGACY_HDMI_HID(true, true),
    LEGACY_SIMULATOR(true, false),
    WIRELESS_DISPLAY(true, true),
}

/** Why a display that Android reports cannot carry LegacyLink. */
enum class UnsupportedReason { PRIVATE_DISPLAY, NOT_A_PRESENTATION_DISPLAY, INVALID }

sealed interface LinkStatus {
    /** The feature flag is off, or the connection mode is Android Auto. */
    data object Off : LinkStatus
    /**
     * Android reports no second screen. That covers "nothing plugged in" and "this phone has no
     * video output on USB-C"; no public API tells the two apart.
     */
    data object NoDisplay : LinkStatus
    data class Unsupported(val reason: UnsupportedReason) : LinkStatus
    /** A usable display is there and LegacyLink is not on it yet. */
    data class Detected(val displayId: Int, val name: String) : LinkStatus
    data class Connected(val displayId: Int, val name: String) : LinkStatus
}

/** The status rules, kept off Android so they can be tested. */
object LegacyLinkRules {
    private const val OWN_PREFIX = "AutoBridge"

    /**
     * The display to use: the one named [preferred] if it is usable (ids change on every replug, so
     * the choice is remembered by name), otherwise the one [RearDisplays.pick] would take.
     */
    fun select(displays: List<RearDisplays.Facts>, preferred: String?): RearDisplays.Facts? {
        val usable = displays.filter { unsupported(it) == null }.filter(::isCandidate)
        return usable.firstOrNull { preferred != null && it.name == preferred } ?: RearDisplays.pick(usable)
    }

    /** Not the phone's own panel and not one of AutoBridge's virtual displays. */
    fun isCandidate(display: RearDisplays.Facts): Boolean =
        display.id != 0 && !display.name.startsWith(OWN_PREFIX)

    fun unsupported(display: RearDisplays.Facts): UnsupportedReason? = when {
        !display.isValid -> UnsupportedReason.INVALID
        display.isPrivate -> UnsupportedReason.PRIVATE_DISPLAY
        !display.isPresentation -> UnsupportedReason.NOT_A_PRESENTATION_DISPLAY
        else -> null
    }

    /** [shownOn] is the display LegacyLink's window is really on, or null when it has none. */
    fun status(
        enabled: Boolean,
        mode: ConnectionMode,
        displays: List<RearDisplays.Facts>,
        preferred: String?,
        shownOn: Int?,
    ): LinkStatus {
        if (!enabled || !mode.usesExternalDisplay) return LinkStatus.Off
        displays.firstOrNull { it.id == shownOn }?.let { return LinkStatus.Connected(it.id, it.name) }
        select(displays, preferred)?.let { return LinkStatus.Detected(it.id, it.name) }
        val rejected = displays.filter(::isCandidate).firstNotNullOfOrNull(::unsupported)
        return rejected?.let { LinkStatus.Unsupported(it) } ?: LinkStatus.NoDisplay
    }
}
