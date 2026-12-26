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
import dev.autobridge.navigation.route.Destination
import dev.autobridge.navigation.route.NativeNavigation
import dev.autobridge.navigation.route.NominatimGeocoder
import dev.autobridge.navigation.route.RouteStatus
import dev.autobridge.navigation.route.RoutingException
import dev.autobridge.navigation.route.SavedPlaces
import kotlinx.coroutines.launch

/**
 * The places saved on the phone: home, work, favorites and recent. Nothing is typed in the car;
 * searching is done on the phone, except for a [query] another app or the assistant sent, whose
 * matches are listed to choose from.
 */
class CarDestinationsScreen(carContext: CarContext, private val query: String? = null) : Screen(carContext) {
    private var found: List<Destination>? = null
    private var failure: String? = null

    init {
        if (query != null) lifecycleScope.launch {
            val point = NominatimGeocoder.coordinates(query)
            try {
                found = if (point != null) listOf(Destination(point, query)) else NativeNavigation.search().search(query)
            } catch (error: RoutingException) {
                found = emptyList()
                failure = RouteStatus.error(carContext, error.error)
            }
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val places = if (query != null) found.orEmpty().map { it.label to it } else buildList {
            SavedPlaces.home(carContext)?.let { add(carContext.getString(R.string.route_home) to it) }
            SavedPlaces.work(carContext)?.let { add(carContext.getString(R.string.route_work) to it) }
            SavedPlaces.favorites(carContext).forEach { add(it.label to it) }
            SavedPlaces.recent(carContext).forEach { add(it.label to it) }
        }.distinctBy { it.second.point }
        val header = Header.Builder()
            .setTitle(query?.take(80) ?: carContext.getString(R.string.route_destinations))
            .setStartHeaderAction(Action.BACK).build()
        val template = ListTemplate.Builder().setHeader(header)
        if (query != null && found == null) return template.setLoading(true).build()
        val limit = carContext.getCarService(ConstraintManager::class.java)
            .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        val empty = failure ?: carContext.getString(if (query != null) R.string.route_no_results else R.string.route_no_places)
        val list = ItemList.Builder().setNoItemsMessage(empty)
        places.take(limit).forEach { (title, place) ->
            list.addItem(Row.Builder().setTitle(title.take(80)).setOnClickListener { go(place) }.build())
        }
        return template.setSingleList(list.build()).build()
    }

    private fun go(place: Destination) {
        lifecycleScope.launch {
            if (NativeNavigation.plan(place)) screenManager.pop()
            else CarToast.makeText(carContext, carContext.getString(R.string.route_no_position), CarToast.LENGTH_LONG).show()
        }
    }
}
