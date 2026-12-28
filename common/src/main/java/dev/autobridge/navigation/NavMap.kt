package dev.autobridge.navigation

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.flow.Flow

/**
 * A still picture of the map for surfaces that paint on a canvas, supplied by :app (which owns the
 * map library) to modules that cannot see it.
 */
object NavMap {
    interface Feed : AutoCloseable {
        /**
         * The latest picture, or null while the map is switched off or not drawn yet. Asking also
         * says what size is wanted. Safe from any thread.
         */
        fun picture(width: Int, height: Int): Bitmap?
        val changes: Flow<*>
        /** The credit the map data asks to be shown with the picture. */
        val attribution: String
    }

    @Volatile
    var open: ((Context) -> Feed)? = null
}
