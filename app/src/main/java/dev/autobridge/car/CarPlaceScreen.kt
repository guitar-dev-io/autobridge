package dev.autobridge.car

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
import androidx.car.app.model.Action
import androidx.car.app.model.CarColor
import androidx.car.app.model.Header
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.versioning.CarAppApiLevels
import androidx.lifecycle.lifecycleScope
import dev.autobridge.R
import dev.autobridge.navigation.route.Destination
import dev.autobridge.navigation.route.Geo
import dev.autobridge.navigation.route.LocationFeed
import dev.autobridge.navigation.route.NativeNavigation
import dev.autobridge.navigation.route.NativeTexts
import dev.autobridge.navigation.route.RoutingException
import dev.autobridge.navigation.route.SavedPlaces
import dev.autobridge.navigation.route.TappedPlace
import kotlinx.coroutines.launch

/**
 * One place: its name, where it is and how far, with Navigate as the obvious next step. For a pin
 * dropped on the map ([lookUp]) the address is fetched once the screen is up; a [named] place keeps its name.
 */
class CarPlaceScreen(carContext: CarContext, private var place: Destination, lookUp: Boolean = false, named: Boolean = false) :
    Screen(carContext) {
    init {
        holdLocation()
        if (lookUp) lifecycleScope.launch {
            try {
                NativeNavigation.search().reverse(place.point)?.let {
                    place = if (named) TappedPlace.withAddress(place, it) else it
                    invalidate()
                }
            } catch (error: RoutingException) {
                // The coordinates already on screen are enough to navigate by.
            }
        }
    }

    override fun onGetTemplate(): Template {
        val parts = place.label.split(", ")
        val away = LocationFeed.fix.value?.point?.let { NativeTexts(carContext).distance(Geo.distance(it, place.point)) }
        val where = Row.Builder().setTitle(away ?: carContext.getString(R.string.route_destinations))
        parts.drop(1).joinToString(", ").takeIf { it.isNotBlank() }?.let { where.addText(it.take(160)) }
        val navigate = Action.Builder().setTitle(carContext.getString(R.string.route_go))
            .setBackgroundColor(CarColor.BLUE)
            .setOnClickListener(::navigate)
        if (carContext.carAppApiLevel >= CarAppApiLevels.LEVEL_4) navigate.setFlags(Action.FLAG_PRIMARY)
        val pane = Pane.Builder()
            .addRow(where.build())
            .addAction(navigate.build())
            .addAction(Action.Builder().setTitle(carContext.getString(R.string.route_save_favorite))
                .setOnClickListener {
                    SavedPlaces.addFavorite(carContext, place)
                    toast(R.string.route_saved_places)
                }.build())
        return PaneTemplate.Builder(pane.build())
            .setHeader(Header.Builder().setTitle(parts.first().take(80)).setStartHeaderAction(Action.BACK).build())
            .build()
    }

    private fun navigate() {
        lifecycleScope.launch {
            if (NativeNavigation.plan(place)) screenManager.popToMap()
            else toast(R.string.route_no_position)
        }
    }

    private fun toast(res: Int) = CarToast.makeText(carContext, carContext.getString(res), CarToast.LENGTH_LONG).show()
}

/** Back to the map, where the route preview waits. */
internal fun ScreenManager.popToMap() {
    if (screenStack.any { it.marker == MAP_MARKER }) popTo(MAP_MARKER) else pop()
}

internal const val MAP_MARKER = "CarMapScreen"
