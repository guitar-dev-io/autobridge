package dev.autobridge.projection.cluster

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences

/**
 * Gives Duo Screen a settings file of its own for the phone's dual display, so arranging panes here
 * never changes what the car shows. Duo Screen reads its store through the application context,
 * which is why that is this wrapper too. The choice of privileged backend is in the same file and is
 * one for the whole app, so [dev.autobridge.duoscreen.system.DuoScreenOps] must be given the real context.
 */
internal class PhoneDisplayContext(base: Context) : ContextWrapper(base) {
    override fun getApplicationContext(): Context = this
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        super.getSharedPreferences(if (name == DUO_PREFS) "${name}_phone" else name, mode)

    companion object { const val DUO_PREFS = "autobridge_duo_screen" }
}
