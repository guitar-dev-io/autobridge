package dev.autobridge.navigation

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The widget's choices. [enabled] is the feature flag: off, nothing anywhere changes. */
data class NavConfig(
    val enabled: Boolean = false,
    val provider: NavProviderId = NavProviderId.GOOGLE_MAPS,
    val dashboard: NavPosition = NavPosition.LEFT,
    val duoScreen: NavPosition = NavPosition.OFF,
    val duoSize: NavSize = NavSize.THIRD,
    val cockpit: Boolean = true,
    val unit: NavUnit = NavUnit.AUTO,
    val showEta: Boolean = true,
    val showRemaining: Boolean = true,
    val showSpeed: Boolean = true
)

object NavSettings {
    private const val PREFS = "autobridge_navigation"
    private val _config = MutableStateFlow(NavConfig())
    val config: StateFlow<NavConfig> = _config.asStateFlow()

    fun current(): NavConfig = _config.value

    /** Called from the Application before any screen draws. */
    fun restore(context: Context) {
        val p = prefs(context)
        val d = NavConfig()
        _config.value = NavConfig(
            enabled = p.getBoolean("enabled", d.enabled),
            provider = named(p.getString("provider", null), d.provider),
            dashboard = named(p.getString("dashboard", null), d.dashboard),
            duoScreen = named(p.getString("duo_position", null), d.duoScreen),
            duoSize = named(p.getString("duo_size", null), d.duoSize),
            cockpit = p.getBoolean("cockpit", d.cockpit),
            unit = named(p.getString("unit", null), d.unit),
            showEta = p.getBoolean("eta", d.showEta),
            showRemaining = p.getBoolean("remaining", d.showRemaining),
            showSpeed = p.getBoolean("speed", d.showSpeed)
        )
    }

    fun update(context: Context, transform: (NavConfig) -> NavConfig) {
        val next = transform(_config.value)
        if (next == _config.value) return
        prefs(context).edit {
            putBoolean("enabled", next.enabled)
            putString("provider", next.provider.name)
            putString("dashboard", next.dashboard.name)
            putString("duo_position", next.duoScreen.name)
            putString("duo_size", next.duoSize.name)
            putBoolean("cockpit", next.cockpit)
            putString("unit", next.unit.name)
            putBoolean("eta", next.showEta)
            putBoolean("remaining", next.showRemaining)
            putBoolean("speed", next.showSpeed)
        }
        _config.value = next
    }

    /** A renamed or unknown stored value falls back instead of throwing. */
    private inline fun <reified T : Enum<T>> named(name: String?, default: T): T =
        enumValues<T>().firstOrNull { it.name == name } ?: default

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
