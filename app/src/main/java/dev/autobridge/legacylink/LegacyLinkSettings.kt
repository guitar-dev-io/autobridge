package dev.autobridge.legacylink

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/** What the secondary pane shows. */
enum class LegacyPanel { MEDIA, WEB }

/** Everything Settings > LegacyLink stores. */
data class LegacyLinkConfig(
    /** The feature flag: off means LegacyLink registers no listener and opens no window. */
    val enabled: Boolean = false,
    val mode: ConnectionMode = ConnectionMode.ANDROID_AUTO,
    val profile: LegacyDisplayProfile = LegacyDisplayProfile.GENERIC_HDMI,
    /** Null follows the profile (and, through it, the display). */
    val resolution: LegacySize? = null,
    /** 0 is automatic. */
    val densityDpi: Int = 0,
    val scaling: LegacyScaling = LegacyScaling.FIT,
    val overscanPercent: Int = 0,
    val autoConnect: Boolean = true,
    /** AutoBridge's own player sounds on the screen even where the phone would keep it (Samsung DeX). */
    val soundOnDisplay: Boolean = true,
    /** Display name; ids change on every replug. */
    val preferredDisplay: String? = null,
    val calibration: TouchCalibration = TouchCalibration.IDENTITY,
    val panes: LegacyPaneLayout = LegacyPaneLayout.FULL,
    val panel: LegacyPanel = LegacyPanel.MEDIA,
    val panelUrl: String = DEFAULT_PANEL_URL,
) {
    val active: Boolean get() = enabled && mode.usesExternalDisplay

    /** The logical picture size asked for, or null to use the display's own. */
    val requestedSize: LegacySize?
        get() = resolution ?: LegacySize(profile.width, profile.height).takeIf { it.valid }

    companion object {
        const val DEFAULT_PANEL_URL = "https://www.openstreetmap.org/"
    }
}

object LegacyLinkSettings {
    private const val PREFS = "autobridge_legacylink"

    fun read(context: Context): LegacyLinkConfig {
        val p = prefs(context)
        val d = LegacyLinkConfig()
        return LegacyLinkConfig(
            enabled = p.getBoolean("enabled", d.enabled),
            mode = p.enum("mode", d.mode),
            profile = p.enum("profile", d.profile),
            resolution = LegacySize.parse(p.getString("resolution", null)),
            densityDpi = p.getInt("densityDpi", d.densityDpi),
            scaling = p.enum("scaling", d.scaling),
            overscanPercent = p.getInt("overscan", d.overscanPercent).coerceIn(0, LegacyViewport.MAX_OVERSCAN_PERCENT),
            autoConnect = p.getBoolean("autoConnect", d.autoConnect),
            soundOnDisplay = p.getBoolean("soundOnDisplay", d.soundOnDisplay),
            preferredDisplay = p.getString("display", null),
            calibration = TouchCalibration.decode(p.getString("calibration", null)),
            panes = p.enum("panes", d.panes),
            panel = p.enum("panel", d.panel),
            panelUrl = p.getString("panelUrl", null)?.takeIf { it.startsWith("https://") } ?: d.panelUrl,
        )
    }

    fun write(context: Context, c: LegacyLinkConfig) = prefs(context).edit {
        putBoolean("enabled", c.enabled)
        putString("mode", c.mode.name)
        putString("profile", c.profile.name)
        putString("resolution", c.resolution?.toString())
        putInt("densityDpi", c.densityDpi)
        putString("scaling", c.scaling.name)
        putInt("overscan", c.overscanPercent)
        putBoolean("autoConnect", c.autoConnect)
        putBoolean("soundOnDisplay", c.soundOnDisplay)
        putString("display", c.preferredDisplay)
        putString("calibration", c.calibration.encode())
        putString("panes", c.panes.name)
        putString("panel", c.panel.name)
        putString("panelUrl", c.panelUrl)
    }

    private inline fun <reified T : Enum<T>> SharedPreferences.enum(key: String, default: T): T =
        getString(key, null)?.let { name -> enumValues<T>().firstOrNull { it.name == name } } ?: default

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
