package dev.autobridge.car

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import dev.autobridge.R
import dev.autobridge.logging.StructuredLog

/**
 * A shared Google Maps link without a position: says so, and hands [destination] to the car's
 * navigation intent rather than searching for its words on AutoBridge's own maps.
 */
class CarMapsOnlyScreen(carContext: CarContext, private val destination: String) : Screen(carContext) {

    override fun onGetTemplate(): Template = MessageTemplate.Builder(
        carContext.getString(R.string.route_share_no_position_about, destination.take(160))
    )
        .setHeader(Header.Builder().setTitle(carContext.getString(R.string.route_share_no_position))
            .setStartHeaderAction(Action.BACK).build())
        .addAction(Action.Builder().setTitle(carContext.getString(R.string.route_share_maps))
            .setOnClickListener(::navigate).build())
        .build()

    private fun navigate() {
        sent = destination to SystemClock.elapsedRealtime()
        val uri = Uri.parse("geo:0,0?q=" + Uri.encode(destination))
        val started = runCatching { carContext.startCarApp(Intent(CarContext.ACTION_NAVIGATE, uri)) }.isSuccess
        StructuredLog.i("CarMapsOnly", "maps hand-off started=$started")
        if (!started) {
            CarToast.makeText(carContext, carContext.getString(R.string.maps_app_missing), CarToast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val BOUNCE_MS = 10_000L
        private var sent: Pair<String, Long>? = null

        /**
         * True when Android Auto gave our own navigation intent back to AutoBridge, which it may
         * when AutoBridge is the car's navigation app. Searching for it would be the guess the
         * screen exists to avoid, so it says to start Google Maps instead.
         */
        fun cameBack(carContext: CarContext, destination: String): Boolean {
            val (words, at) = sent ?: return false
            if (words.trim() != destination || SystemClock.elapsedRealtime() - at > BOUNCE_MS) return false
            sent = null
            CarToast.makeText(carContext, carContext.getString(R.string.route_share_maps_came_back), CarToast.LENGTH_LONG).show()
            return true
        }
    }
}
