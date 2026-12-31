package dev.autobridge.navigation.route

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.core.state.RuntimeContextStore
import dev.autobridge.remote.CarScreenController
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

/**
 * Opens a place shared from another app on AutoBridge's own map. With AutoBridge on the car screen
 * the car's map comes up with the way there, waiting for Start; without it the phone's map does,
 * and the place also waits for the car. Reading a shortened link asks the network, which outlives
 * the share screen, so it does not run in that activity's scope.
 */
object SharedPlaceOpener {
    private val scope = MainScope()

    fun open(activity: Activity, text: String) {
        val app = activity.applicationContext
        if (!RouteSettings.current().routingEnabled) {
            // The page that holds the switch.
            say(app, R.string.route_off_toast)
            activity.startActivity(NativeNavigationActivity.intent(activity))
            return
        }
        val car = CarScreenController.host()
        if (car == null) {
            // Started while the share screen is in front; a start from the background is refused.
            activity.startActivity(NavigationMapActivity.intent(activity).putExtra(NavigationMapActivity.EXTRA_SHARED, text))
            return
        }
        say(app, R.string.route_share_reading)
        scope.launch {
            val found = SharedPlace.read(text) ?: return@launch say(app, R.string.route_no_results)
            val place = found.place
            when {
                // Only words: the car lists what they match.
                place == null -> car.openNavigation(found.query)
                NativeNavigation.sendToCar(place, connected = true) -> {
                    car.showMap()
                    say(app, R.string.route_share_opened)
                }
                else -> say(app, R.string.route_no_position)
            }
        }
    }

    /** Keeps [place] for the car when none is connected, so that it is offered there. */
    suspend fun keepForCar(context: Context, place: Destination) {
        if (RuntimeContextStore.context.value.connected) return
        if (NativeNavigation.sendToCar(place, connected = false)) say(context, R.string.route_send_waiting)
    }

    private fun say(context: Context, text: Int) = Toast.makeText(context.applicationContext, text, Toast.LENGTH_LONG).show()
}
