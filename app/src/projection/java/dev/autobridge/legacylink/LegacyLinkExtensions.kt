package dev.autobridge.legacylink

import android.content.Context
import android.content.Intent

internal object LegacyLinkExtensions {
    fun duoScreenIntent(context: Context): Intent = Intent(context, LegacyDuoScreenActivity::class.java)
}
