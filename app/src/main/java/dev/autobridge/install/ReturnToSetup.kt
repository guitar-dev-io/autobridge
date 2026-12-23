package dev.autobridge.install

import android.content.Context

/**
 * Remembers, across the reinstall that ends this process, that the Android Auto setup page asked
 * for it, so the next start goes back to that page instead of leaving the user on Home.
 */
object ReturnToSetup {
    private const val PREFS = "autobridge_return_to_setup"
    private const val KEY_SINCE = "since"

    /** A flag left by a reinstall that never happened stops counting after this. */
    private const val MAX_AGE_MS = 5 * 60 * 1000L

    /** Written synchronously: the process may be killed right after. */
    fun mark(context: Context) {
        prefs(context).edit().putLong(KEY_SINCE, System.currentTimeMillis()).commit()
    }

    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_SINCE).apply()
    }

    /** True once, when [mark] was called recently. */
    fun take(context: Context): Boolean {
        val since = prefs(context).getLong(KEY_SINCE, 0L)
        if (since == 0L) return false
        clear(context)
        return System.currentTimeMillis() - since in 0..MAX_AGE_MS
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
