package dev.autobridge.navigation

import android.content.Context
import kotlinx.coroutines.flow.Flow

/**
 * The speed for the widget, supplied by :app (which owns the car, GPS and OBD sources) to modules
 * that cannot see them.
 */
object NavSpeed {
    interface Feed : AutoCloseable {
        /** The current reading in km/h, or null when no source has one. */
        fun kmh(): Float?
        val changes: Flow<*>
    }

    @Volatile
    var open: ((Context) -> Feed)? = null
}
