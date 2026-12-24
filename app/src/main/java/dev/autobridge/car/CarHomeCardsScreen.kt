package dev.autobridge.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import dev.autobridge.R
import dev.autobridge.library.HomeSection

/**
 * Chooses the car home's six cards ([HomeCards]): the six places, then what goes in the one tapped.
 * Six rows is what every head unit's list allows. The phone has the same under Appearance.
 */
class CarHomeCardsScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        HomeCards.read(carContext).forEachIndexed { slot, section ->
            list.addItem(
                Row.Builder()
                    .setTitle(HomeCards.title(carContext, section))
                    .addText(HomeCards.placeName(carContext, slot))
                    .setImage(CarIcons.of(carContext, section.iconRes))
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(CarHomeCardPickScreen(carContext, slot)) }
                    .build()
            )
        }
        return listTemplate(carContext, carContext.getString(R.string.car_home_cards_title), list.build())
    }

    companion object {
        const val MARKER = "CarHomeCardsScreen"

        internal fun listTemplate(carContext: CarContext, title: String, list: ItemList): Template {
            val template = ListTemplate.Builder().setSingleList(list)
            if (carContext.carAppApiLevel >= 7) {
                template.setHeader(Header.Builder().setTitle(title).setStartHeaderAction(Action.BACK).build())
            } else {
                @Suppress("DEPRECATION")
                template.setTitle(title).setHeaderAction(Action.BACK)
            }
            return template.build()
        }
    }
}

/** Every section a card can open; a tap puts it in [slot] and returns to the six places. */
internal class CarHomeCardPickScreen(
    carContext: CarContext,
    private val slot: Int,
    private val page: Int = 0
) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val cards = HomeCards.read(carContext)
        // What is not on the home yet comes first: a six-row host shows five to a page.
        val (shown, others) = HomeCards.choices.filterNot { it == cards[slot] }.partition { it in cards }
        val paged = CarListPaging.page(carContext, others + shown, page)
        val list = ItemList.Builder()
        paged.items.forEach { section ->
            val row = Row.Builder()
                .setTitle(HomeCards.title(carContext, section))
                .setImage(CarIcons.of(carContext, section.iconRes))
                .setOnClickListener { pick(section) }
            val at = cards.indexOf(section)
            if (at >= 0) row.addText(HomeCards.swapNote(carContext, at))
            list.addItem(row.build())
        }
        if (paged.hasMore) {
            list.addItem(
                Row.Builder().setTitle(carContext.getString(R.string.car_iptv_show_more))
                    .setOnClickListener { screenManager.push(CarHomeCardPickScreen(carContext, slot, page + 1)) }
                    .build()
            )
        }
        return CarHomeCardsScreen.listTemplate(
            carContext, HomeCards.placeName(carContext, slot), list.build()
        )
    }

    private fun pick(section: HomeSection) {
        HomeCards.place(carContext, slot, section)
        screenManager.popTo(CarHomeCardsScreen.MARKER)
    }
}
