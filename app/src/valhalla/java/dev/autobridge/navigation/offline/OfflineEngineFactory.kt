package dev.autobridge.navigation.offline

import android.content.Context
import dev.autobridge.navigation.route.OfflineEngine

object OfflineEngineFactory {
    fun create(context: Context, store: RegionStore, onDamaged: () -> Unit): OfflineEngine? =
        ValhallaOfflineEngine(context.applicationContext, store, onDamaged)
}
