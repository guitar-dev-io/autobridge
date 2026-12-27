package dev.autobridge.legacylink

import android.content.Context
import android.content.Intent

/** The Play build has no Duo Screen; LegacyLink's own split is what it offers. */
internal object LegacyLinkExtensions {
    @Suppress("UNUSED_PARAMETER")
    fun duoScreenIntent(context: Context): Intent? = null
}
