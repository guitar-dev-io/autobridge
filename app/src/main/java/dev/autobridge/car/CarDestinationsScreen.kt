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
import dev.autobridge.navigation.route.SavedPlaces
import kotlinx.coroutines.launch

/**
 * The places saved on the phone: home, work, favorites and recent. Nothing is typed in the car;
 * searching is done on the phone.
 */
class CarDestinationsScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val places = buildList {
            SavedPlaces.home(carContext)?.let { add(carContext.getString(R.string.route_home) to it) }
            SavedPlaces.work(carContext)?.let { add(carContext.getString(R.string.route_work) to it) }
            SavedPlaces.favorites(carContext).forEach { add(it.label to it) }
            SavedPlaces.recent(carContext).forEach { add(it.label to it) }
        }.distinctBy { it.second.point }
        val limit = carContext.getCarService(ConstraintManager::class.java)
            .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        val list = ItemList.Builder().setNoItemsMessage(carContext.getString(R.string.route_no_places))
        places.take(limit).forEach { (title, place) ->
            list.addItem(Row.Builder().setTitle(title.take(80)).setOnClickListener { go(place) }.build())
        }
        return ListTemplate.Builder()
            .setHeader(Header.Builder().setTitle(carContext.getString(R.string.route_destinations))
                .setStartHeaderAction(Action.BACK).build())
            .setSingleList(list.build())
            .build()
    }

    private fun go(place: Destination) {
        lifecycleScope.launch {
            if (NativeNavigation.plan(place)) screenManager.pop()
            else CarToast.makeText(carContext, carContext.getString(R.string.route_no_position), CarToast.LENGTH_LONG).show()
        }
    }
}
