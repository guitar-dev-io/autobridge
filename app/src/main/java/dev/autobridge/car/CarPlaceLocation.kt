package dev.autobridge.car

import androidx.car.app.Screen
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import dev.autobridge.navigation.route.GeoPoint
import dev.autobridge.navigation.route.LocationFeed
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps the position coming while this screen shows. The map lets go of it as soon as another
 * screen covers it, and the distances and nearby searches here need one of their own.
 */
internal fun Screen.holdLocation() {
    lifecycle.addObserver(object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            LocationFeed.acquire(carContext)
            // The distances appear once there is somewhere to measure from.
            if (LocationFeed.fix.value == null) lifecycleScope.launch {
                if (awaitPosition() != null) invalidate()
            }
        }

        override fun onStop(owner: LifecycleOwner) = LocationFeed.release(carContext)
    })
}

/** The first position of any kind: a rough one is enough to search around. */
internal suspend fun awaitPosition(): GeoPoint? =
    withTimeoutOrNull(POSITION_WAIT_MS) { LocationFeed.fix.filterNotNull().first() }?.point

private const val POSITION_WAIT_MS = 12_000L
