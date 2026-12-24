package dev.autobridge.phonesplit

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/** Phone split's switch (off until turned on) and the arrangement it was left in. */
object PhoneSplitStore {
    private const val PREFS = "autobridge_phone_split"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_APP = "app_package"
    private const val KEY_LAYOUT = "layout"
    private const val KEY_SWAPPED = "swapped"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)
    fun setEnabled(context: Context, enabled: Boolean) = prefs(context).edit { putBoolean(KEY_ENABLED, enabled) }

    fun appPackage(context: Context): String? = prefs(context).getString(KEY_APP, null)
    fun setAppPackage(context: Context, packageName: String) = prefs(context).edit { putString(KEY_APP, packageName) }

    fun layout(context: Context): PhoneSplitLayout {
        val name = prefs(context).getString(KEY_LAYOUT, null)
        return PhoneSplitLayout.entries.firstOrNull { it.name == name } ?: PhoneSplitLayout.HALF
    }
    fun setLayout(context: Context, layout: PhoneSplitLayout) = prefs(context).edit { putString(KEY_LAYOUT, layout.name) }

    fun isSwapped(context: Context): Boolean = prefs(context).getBoolean(KEY_SWAPPED, false)
    fun setSwapped(context: Context, swapped: Boolean) = prefs(context).edit { putBoolean(KEY_SWAPPED, swapped) }
}
