package dev.autobridge.car

import android.net.Uri
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import dev.autobridge.R
import dev.autobridge.library.StreamingFavoritesStore
import dev.autobridge.library.StreamingLinks

/**
 * Favourite streaming sites on the car: tap a saved one to remove it, tap a suggestion from the
 * Streaming catalog to add it. Car App templates have no text field, so what is offered to add is
 * the catalog; any other address is added on the phone (Streaming > Add favorite).
 */
class CarStreamingFavoritesScreen(carContext: CarContext, private val page: Int = 0) : Screen(carContext) {
    private companion object {
        /** Enough suggestions to start from without burying the saved rows under the catalog. */
        const val SUGGESTED_ROWS = 6
    }

    override fun onGetTemplate(): Template {
        val saved = StreamingFavoritesStore.list(carContext)
        val savedUrls = saved.map { it.url }.toSet()
        val rows = mutableListOf<Row>()

        saved.forEach { favorite ->
            rows.add(
                Row.Builder()
                    .setTitle(favorite.title)
                    .setImage(CarIcons.of(carContext, R.drawable.ic_browser_star))
                    .addText(carContext.getString(R.string.car_streaming_tap_to_remove, host(favorite.url)))
                    .setOnClickListener {
                        screenManager.push(
                            CarConfirmClearScreen.remove(carContext, favorite.title, host(favorite.url)) {
                                StreamingFavoritesStore.remove(carContext, favorite.url)
                                CarToast.makeText(carContext, carContext.getString(R.string.car_streaming_removed, favorite.title), CarToast.LENGTH_SHORT).show()
                                invalidate()
                            }
                        )
                    }
                    .build()
            )
        }
        StreamingLinks.all.filterNot { it.url in savedUrls }.take(SUGGESTED_ROWS).forEach { link ->
            rows.add(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_streaming_add, link.title))
                    .setImage(CarIcons.of(carContext, CarIcons.ADD))
                    .addText(host(link.url))
                    .setOnClickListener {
                        StreamingFavoritesStore.add(carContext, link.title, link.url)
                        CarToast.makeText(carContext, carContext.getString(R.string.car_streaming_added, link.title), CarToast.LENGTH_SHORT).show()
                        invalidate()
                    }
                    .build()
            )
        }
        val list = ItemList.Builder()
        val paged = CarListPaging.page(carContext, rows, page)
        paged.items.forEach { list.addItem(it) }
        if (paged.hasMore) {
            list.addItem(
                Row.Builder().setTitle(carContext.getString(R.string.car_iptv_show_more))
                    .setOnClickListener { screenManager.push(CarStreamingFavoritesScreen(carContext, page + 1)) }
                    .build()
            )
        }
        return ListTemplate.Builder()
            .setSingleList(list.build())
            .setHeader(
                Header.Builder()
                    .setTitle(carContext.getString(R.string.car_streaming_manage))
                    .setStartHeaderAction(Action.BACK)
                    .build()
            )
            .build()
    }

    private fun host(url: String): String = runCatching { Uri.parse(url).host }.getOrNull()?.removePrefix("www.") ?: url
}
