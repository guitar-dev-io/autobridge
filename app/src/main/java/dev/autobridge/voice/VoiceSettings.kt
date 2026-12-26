package dev.autobridge.voice

import android.content.Context
import androidx.core.content.edit

/**
 * Settings &gt; Voice Recognition, persisted in SharedPreferences like every other settings store
 * here (see [dev.autobridge.settings.AppPreferences]). Speech itself is recognised by the phone's
 * own speech service; a phone without one has no voice input.
 */
object VoiceSettings {
    internal const val PREFS = "autobridge_voice"
    private const val KEY_AUTO_EXECUTE = "auto_execute"

    /** Run a recognised safe command straight away instead of showing it for confirmation. */
    fun autoExecute(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_EXECUTE, true)
    fun setAutoExecute(context: Context, value: Boolean) =
        prefs(context).edit { putBoolean(KEY_AUTO_EXECUTE, value) }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
