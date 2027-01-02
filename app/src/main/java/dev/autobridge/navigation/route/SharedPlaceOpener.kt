package dev.autobridge.navigation.route

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.browser.MapsHandoff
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
                found.onlyForMaps -> {
                    car.offerMaps(found.query)
                    say(app, R.string.route_share_no_position_car)
                }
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

    /** Says on the phone that a link has no position, and offers Google Maps for [destination]. */
    fun offerMaps(activity: Activity, destination: String) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.route_share_no_position)
            .setMessage(activity.getString(R.string.route_share_no_position_about, destination))
            .setPositiveButton(R.string.route_share_maps) { _, _ -> navigateInMaps(activity, destination) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun navigateInMaps(activity: Activity, destination: String) {
        val navigate = Intent(Intent.ACTION_VIEW, Uri.parse(MapsHandoff.navigationUri(destination)))
            .setPackage(MapsHandoff.MAPS_PACKAGE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { activity.startActivity(navigate) }.isFailure) return say(activity, R.string.maps_app_missing)
        // One guide at a time, as when a trip is handed to another app.
        if (NativeNavigation.session.state.value.phase != SessionPhase.IDLE) NativeNavigation.stop()
    }

    /** Keeps [place] for the car when none is connected, so that it is offered there. */
    suspend fun keepForCar(context: Context, place: Destination) {
        if (RuntimeContextStore.context.value.connected) return
        if (NativeNavigation.sendToCar(place, connected = false)) say(context, R.string.route_send_waiting)
    }

    private fun say(context: Context, text: Int) = Toast.makeText(context.applicationContext, text, Toast.LENGTH_LONG).show()
}
