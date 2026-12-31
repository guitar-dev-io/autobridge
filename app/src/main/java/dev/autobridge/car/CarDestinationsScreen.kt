package dev.autobridge.car

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.lifecycle.lifecycleScope
import dev.autobridge.R
import dev.autobridge.fuel.CarVehicleData
import dev.autobridge.navigation.route.Destination
import dev.autobridge.navigation.route.LocationFeed
import dev.autobridge.navigation.route.NativeNavigation
import dev.autobridge.navigation.route.NominatimGeocoder
import dev.autobridge.navigation.route.RouteStatus
import dev.autobridge.navigation.route.RoutingException
import dev.autobridge.navigation.route.SavedPlaces
import kotlinx.coroutines.launch

/**
 * The places saved on the phone: home, work, favorites and recent. Nothing is typed in the car;
 * searching is done on the phone, except for a [query] another app or the assistant sent, whose
 * matches are listed to choose from. Above them, one press finds fuel, parking or coffee nearby;
 * that list is this screen again with [nearby] set.
 */
class CarDestinationsScreen(
    carContext: CarContext,
    private val query: String? = null,
    private val nearby: String? = null
) : Screen(carContext) {
    private var found: List<Destination>? = null
    private var failure: String? = null

    private val searches = query != null || nearby != null

    init {
        holdLocation()
        if (searches) lifecycleScope.launch {
            try {
                found = when {
                    query != null -> NominatimGeocoder.coordinates(query)?.let { listOf(Destination(it, query)) }
                        ?: NativeNavigation.places.search(query, LocationFeed.fix.value?.point).places.map { it.place }
                    else -> awaitPosition()?.let { NativeNavigation.places.nearby(nearby!!, it).places.map { found -> found.place } } ?: run {
                        failure = carContext.getString(R.string.route_no_position)
                        emptyList()
                    }
                }
            } catch (error: RoutingException) {
                found = emptyList()
                failure = RouteStatus.searchError(carContext, error.error)
            }
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val places = if (searches) found.orEmpty().map { it.label to it } else buildList {
            SavedPlaces.home(carContext)?.let { add(carContext.getString(R.string.route_home) to it) }
            SavedPlaces.work(carContext)?.let { add(carContext.getString(R.string.route_work) to it) }
            SavedPlaces.favorites(carContext).forEach { add(it.label to it) }
            SavedPlaces.recent(carContext).forEach { add(it.label to it) }
        }.distinctBy { it.second.point }
        val header = Header.Builder()
            .setTitle(query?.take(80) ?: carContext.getString(NEARBY[nearby] ?: R.string.route_destinations))
            .setStartHeaderAction(Action.BACK).build()
        val template = ListTemplate.Builder().setHeader(header)
        if (searches && found == null) return template.setLoading(true).build()
        val limit = carContext.getCarService(ConstraintManager::class.java)
            .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        val empty = failure ?: carContext.getString(if (searches) R.string.route_no_results else R.string.route_no_places)
        val list = ItemList.Builder().setNoItemsMessage(empty)
        var room = limit
        if (!searches) {
            list.addItem(Row.Builder().setTitle(carContext.getString(R.string.route_search_places)).setBrowsable(true)
                .setOnClickListener { screenManager.push(CarPlaceSearchScreen(carContext)) }.build())
            room--
        }
        // Sent from the phone and still waiting: what the driver came here for.
        NativeNavigation.interrupted.value?.takeIf { !searches && it.sent }?.let { sent ->
            list.addItem(placeRow(carContext, carContext.getString(R.string.route_sent, sent.destination.label.substringBefore(',')), sent.destination) {
                lifecycleScope.launch {
                    if (NativeNavigation.resume()) screenManager.popToMap()
                    else CarToast.makeText(carContext, carContext.getString(R.string.route_no_position), CarToast.LENGTH_LONG).show()
                }
            })
            room--
        }
        // Fuel for a car that says it burns some, a charger for one that says it has a battery; both while it says nothing.
        val fuel = CarVehicleData.fuelPercent != null
        val battery = CarVehicleData.batteryPercent != null
        if (!searches) NEARBY.filterKeys {
            !(it == "fuel" && battery && !fuel) && !(it == "charging_station" && fuel && !battery)
        }.forEach { (kind, label) ->
            list.addItem(Row.Builder().setTitle(carContext.getString(label)).setBrowsable(true)
                .setOnClickListener { screenManager.push(CarDestinationsScreen(carContext, nearby = kind)) }.build())
            room--
        }
        places.take(room.coerceAtLeast(0)).forEach { (title, place) ->
            // A saved place is known already; a found one is shown first.
            list.addItem(placeRow(carContext, title, place) {
                if (searches) screenManager.push(CarPlaceScreen(carContext, place)) else go(place)
            })
        }
        return template.setSingleList(list.build()).build()
    }

    private fun go(place: Destination) {
        lifecycleScope.launch {
            if (NativeNavigation.plan(place)) screenManager.popToMap()
            else CarToast.makeText(carContext, carContext.getString(R.string.route_no_position), CarToast.LENGTH_LONG).show()
        }
    }

    private companion object {
        val NEARBY = linkedMapOf(
            "fuel" to R.string.route_near_fuel,
            "charging_station" to R.string.route_near_charging,
            "parking" to R.string.route_near_parking,
            "cafe" to R.string.route_near_cafe
        )
    }
}
