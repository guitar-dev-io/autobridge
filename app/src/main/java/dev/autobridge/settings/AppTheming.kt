package dev.autobridge.settings

import android.app.Activity
import android.app.Application
import android.os.Bundle
import dev.autobridge.R
import dev.autobridge.design.AccentColor
import dev.autobridge.design.ThemeHolder
import java.util.WeakHashMap

/**
 * Puts the Appearance choice on each activity's Android theme, before its window exists.
 *
 * The pages draw themselves from [ThemeHolder.palette], but menus, popups, spinners, pickers,
 * switches and dialogs take their look from the activity's theme, which XML fixes as dark. So an
 * activity on [R.style.AppTheme] gets the light twin when the palette is light, and the user's
 * accent on top of either. One hook for every activity, instead of themed menus one call at a time.
 *
 * A page left in the back stack while the look changes is recreated when it comes back to the
 * front, so Back never lands on the old theme.
 *
 * An activity with a theme of its own (the browser's two faces, the translucent share target, the
 * licences screen, car-facing surfaces) is left alone.
 */
object AppTheming : Application.ActivityLifecycleCallbacks {

    /** The look each themed activity was built with: the choices and whether the palette was light. */
    private val builtWith = WeakHashMap<Activity, Pair<Any, Boolean>>()

    private fun currentLook(): Pair<Any, Boolean> = ThemeHolder.spec to ThemeHolder.palette.isLight

    override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
        val onAppTheme = runCatching {
            activity.packageManager.getActivityInfo(activity.componentName, 0).themeResource == R.style.AppTheme
        }.getOrDefault(false)
        if (!onAppTheme) return
        AppearanceStore.refreshPalette(activity)
        val light = ThemeHolder.palette.isLight
        builtWith[activity] = currentLook()
        if (light) activity.setTheme(R.style.AppThemeLight)
        activity.theme.applyStyle(accentOverlay(ThemeHolder.spec.accent, light), true)
    }

    private fun accentOverlay(accent: AccentColor, light: Boolean): Int = when (accent) {
        AccentColor.SKY -> if (light) R.style.AccentOverlay_Sky_Light else R.style.AccentOverlay_Sky_Dark
        AccentColor.TEAL -> if (light) R.style.AccentOverlay_Teal_Light else R.style.AccentOverlay_Teal_Dark
        AccentColor.AMBER -> if (light) R.style.AccentOverlay_Amber_Light else R.style.AccentOverlay_Amber_Dark
        AccentColor.VIOLET -> if (light) R.style.AccentOverlay_Violet_Light else R.style.AccentOverlay_Violet_Dark
        AccentColor.ROSE -> if (light) R.style.AccentOverlay_Rose_Light else R.style.AccentOverlay_Rose_Dark
        AccentColor.LIME -> if (light) R.style.AccentOverlay_Lime_Light else R.style.AccentOverlay_Lime_Dark
        AccentColor.SAGE -> if (light) R.style.AccentOverlay_Sage_Light else R.style.AccentOverlay_Sage_Dark
        AccentColor.CRIMSON -> if (light) R.style.AccentOverlay_Crimson_Light else R.style.AccentOverlay_Crimson_Dark
        AccentColor.STEEL -> if (light) R.style.AccentOverlay_Steel_Light else R.style.AccentOverlay_Steel_Dark
        AccentColor.CHAMPAGNE -> if (light) R.style.AccentOverlay_Champagne_Light else R.style.AccentOverlay_Champagne_Dark
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityResumed(activity: Activity) {
        val built = builtWith[activity] ?: return
        // System and Auto modes can move on with the clock, so the palette is re-resolved first.
        AppearanceStore.refreshPalette(activity)
        if (built != currentLook()) activity.recreate()
    }
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) {
        builtWith.remove(activity)
    }
}
