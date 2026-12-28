package dev.autobridge.navigation.offline

import android.content.Context
import dev.autobridge.navigation.route.OfflineEngine

/** A build with `autobridge.offlineRouting=false`: no engine, so every route comes from the server. */
object OfflineEngineFactory {
    fun create(context: Context, store: RegionStore, onDamaged: () -> Unit): OfflineEngine? = null
}
