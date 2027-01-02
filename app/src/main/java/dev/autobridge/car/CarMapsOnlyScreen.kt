package dev.autobridge.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import dev.autobridge.R

/**
 * A shared Google Maps link without a position: says so, and where to go next, rather than searching
 * for its words on AutoBridge's own maps. There is no button to Google Maps: Android Auto gives our
 * navigation intent back to AutoBridge when it is the car's navigation app.
 */
class CarMapsOnlyScreen(carContext: CarContext, private val destination: String) : Screen(carContext) {

    override fun onGetTemplate(): Template = MessageTemplate.Builder(
        carContext.getString(R.string.route_share_no_position_car_about, destination.take(160))
    )
        .setHeader(Header.Builder().setTitle(carContext.getString(R.string.route_share_no_position))
            .setStartHeaderAction(Action.BACK).build())
        .build()
}
