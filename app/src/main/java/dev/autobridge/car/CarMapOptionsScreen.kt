package dev.autobridge.car

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.model.Toggle
import dev.autobridge.BuildConfig
import dev.autobridge.R
import dev.autobridge.navigation.offline.OfflineStatus
import dev.autobridge.navigation.route.GeoPoint
import dev.autobridge.navigation.route.RouteConfig
import dev.autobridge.navigation.route.RouteSettings

/**
 * How the map looks, as the same switches the phone has, and whether offline maps are ready here.
 * The switches work while driving, like the voice button on the map. Downloading maps stays on the
 * phone. [point] is taken from the map screen, which lets go of the position when this one covers it.
 */
class CarMapOptionsScreen(carContext: CarContext, private val point: GeoPoint?) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val config = RouteSettings.current()
        val rows = ItemList.Builder()
            .addItem(switch(R.string.route_view_perspective, R.drawable.ic_map_3d, config.perspective,
                R.string.route_view_while_navigating) { it, on -> it.copy(perspective = on) })
            .addItem(switch(R.string.route_view_heading_up, R.drawable.ic_menu_navigation, config.headingUp) { it, on ->
                it.copy(headingUp = on)
            })
            .addItem(switch(R.string.route_view_floating_car, R.drawable.ic_menu_map, config.floatingMap,
                R.string.route_view_while_navigating) { it, on -> it.copy(floatingMap = on) })
        if (BuildConfig.OFFLINE_ROUTING) rows.addItem(
            row(R.string.offline_title, R.drawable.ic_browser_download)
                .addText(OfflineStatus.here(carContext, point))
                .setOnClickListener {
                    CarToast.makeText(carContext, carContext.getString(R.string.route_offline_on_phone), CarToast.LENGTH_LONG).show()
                }
                .build()
        )
        return ListTemplate.Builder()
            .setHeader(
                Header.Builder()
                    .setTitle(carContext.getString(R.string.route_view))
                    .setStartHeaderAction(Action.BACK)
                    .build()
            )
            .setSingleList(rows.build())
            .build()
    }

    private fun row(@StringRes title: Int, @DrawableRes icon: Int) =
        Row.Builder().setTitle(carContext.getString(title)).setImage(CarIcons.of(carContext, icon))

    private fun switch(
        @StringRes title: Int, @DrawableRes icon: Int, checked: Boolean, @StringRes caption: Int? = null,
        change: (RouteConfig, Boolean) -> RouteConfig
    ): Row = row(title, icon)
        .apply { caption?.let { addText(carContext.getString(it)) } }
        .setToggle(Toggle.Builder { on -> RouteSettings.update(carContext) { change(it, on) } }.setChecked(checked).build())
        .build()
}
