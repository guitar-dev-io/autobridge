package dev.autobridge.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import androidx.lifecycle.lifecycleScope
import dev.autobridge.R
import dev.autobridge.navigation.route.Destination
import dev.autobridge.navigation.route.Geo
import dev.autobridge.navigation.route.LocationFeed
import dev.autobridge.navigation.route.NativeNavigation
import dev.autobridge.navigation.route.NativeTexts
import dev.autobridge.navigation.route.RouteStatus
import dev.autobridge.navigation.route.RoutingException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Search from the car, by the host's keyboard or voice. The request goes out on Search only: the
 * public server does not allow searching as you type. The host blocks typing while driving.
 */
class CarPlaceSearchScreen(carContext: CarContext) : Screen(carContext) {
    private var query = ""
    private var found: List<Destination>? = null
    private var failure: String? = null
    private var running: Job? = null

    init {
        holdLocation()
    }

    private fun search(text: String) {
        if (text.isBlank()) return
        query = text
        running?.cancel()
        failure = null
        running = lifecycleScope.launch {
            try {
                found = NativeNavigation.places.search(text, LocationFeed.fix.value?.point).places.map { it.place }
            } catch (error: RoutingException) {
                found = emptyList()
                failure = RouteStatus.searchError(carContext, error.error)
            }
            running = null
            invalidate()
        }
        invalidate()
    }

    override fun onGetTemplate(): Template {
        val builder = SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchSubmitted(searchText: String) = search(searchText)
        })
            .setHeaderAction(Action.BACK)
            .setInitialSearchText(query)
            .setSearchHint(carContext.getString(R.string.route_search_hint))
            .setShowKeyboardByDefault(found == null)
        if (running?.isActive == true) return builder.setLoading(true).build()
        val list = ItemList.Builder()
            .setNoItemsMessage(failure ?: carContext.getString(
                if (found == null) R.string.route_search_press else R.string.route_no_results))
        found.orEmpty().take(CarListPaging.limit(carContext)).forEach { place ->
            list.addItem(placeRow(carContext, place.label, place) {
                screenManager.push(CarPlaceScreen(carContext, place))
            })
        }
        return builder.setItemList(list.build()).build()
    }
}

/** The name alone as the title; how far and where, underneath. */
internal fun placeRow(carContext: CarContext, title: String, place: Destination, onClick: () -> Unit): Row {
    val parts = title.split(", ")
    val row = Row.Builder().setTitle(parts.first().take(80)).setOnClickListener(onClick)
    val away = LocationFeed.fix.value?.point?.let {
        NativeTexts(carContext)
            .distance(Geo.distance(it, place.point))
    }
    val detail = listOfNotNull(away, parts.drop(1).take(2).joinToString(", ").takeIf { it.isNotBlank() })
        .joinToString(" \u00b7 ")
    if (detail.isNotEmpty()) row.addText(detail.take(120))
    return row.build()
}
