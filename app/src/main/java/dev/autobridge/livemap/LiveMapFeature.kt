package dev.autobridge.livemap

import android.content.Context
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.core.content.edit
import dev.autobridge.browser.MapsHandoff
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The switch for the experimental live map. Off until the user turns it on, and while it is off
 * nothing of it is on any screen: the home and Multi-app are laid out exactly as without it.
 */
object LiveMapFeature {
    const val MAPS_PACKAGE = MapsHandoff.MAPS_PACKAGE

    /** How much of the car home the map takes. */
    enum class Size { COMPACT, EXPANDED, FULLSCREEN }

    private const val PREFS = "autobridge_live_map"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SIZE = "size"

    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> = _changes

    /** Sharing one app needs Android 14; before that only the entire screen can be captured. */
    @get:ChecksSdkIntAtLeast(api = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    val isSupported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    fun isEnabled(context: Context): Boolean = isSupported && prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit { putBoolean(KEY_ENABLED, on) }
        _changes.value++
    }

    /** Fullscreen is never remembered: a new drive starts on the home, not on a map over it. */
    fun size(context: Context): Size =
        if (prefs(context).getString(KEY_SIZE, null) == Size.EXPANDED.name) Size.EXPANDED else Size.COMPACT

    fun setSize(context: Context, size: Size) {
        if (size != Size.FULLSCREEN) prefs(context).edit { putString(KEY_SIZE, size.name) }
    }

    fun isMapsInstalled(context: Context): Boolean =
        context.packageManager.getLaunchIntentForPackage(MAPS_PACKAGE) != null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
