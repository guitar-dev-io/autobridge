package dev.autobridge.car

import android.net.Uri
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.CarColor
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import dev.autobridge.R
import dev.autobridge.entertainment.WebBookmark
import dev.autobridge.entertainment.WebBookmarkStore

/**
 * Manage the user-editable web bookmarks opened from [CarSavedScreen]. Car App templates cannot host a
 * text field, so new entries are added from a curated suggestion set; existing entries can be
 * removed, after a confirmation. All changes persist through [WebBookmarkStore].
 */
class CarBookmarksScreen(carContext: CarContext, private val page: Int = 0) : Screen(carContext) {
    private val suggestions = listOf(
        WebBookmark("YouTube", "https://m.youtube.com"),
        WebBookmark("YouTube Music", "https://music.youtube.com"),
        WebBookmark("Google", "https://www.google.com"),
        WebBookmark("Google Maps", "https://maps.google.com"),
        WebBookmark("Google News", "https://news.google.com"),
        WebBookmark("Wikipedia", "https://www.wikipedia.org"),
        WebBookmark("Spotify", "https://open.spotify.com"),
        WebBookmark("SoundCloud", "https://soundcloud.com")
    )

    override fun onGetTemplate(): Template {
        val saved = WebBookmarkStore.list(carContext)
        val savedUrls = saved.map { it.url }.toSet()
        val rows = mutableListOf<Row>()

        saved.forEach { bookmark ->
            rows.add(
                Row.Builder()
                    .setTitle(bookmark.title)
                    .setImage(CarIcons.of(carContext, R.drawable.ic_browser_bookmarks))
                    .addText(carContext.getString(R.string.car_bookmarks_tap_to_remove, host(bookmark.url)))
                    .setOnClickListener {
                        screenManager.push(
                            CarConfirmClearScreen.remove(carContext, bookmark.title, host(bookmark.url)) {
                                WebBookmarkStore.remove(carContext, bookmark.url)
                                CarToast.makeText(
                                    carContext,
                                    carContext.getString(R.string.car_bookmarks_removed, bookmark.title),
                                    CarToast.LENGTH_SHORT
                                ).show()
                                invalidate()
                            }
                        )
                    }
                    .build()
            )
        }

        suggestions.filterNot { it.url in savedUrls }.forEach { suggestion ->
            rows.add(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_bookmarks_add, suggestion.title))
                    .setImage(CarIcons.of(carContext, CarIcons.ADD))
                    .addText(host(suggestion.url))
                    .setOnClickListener {
                        if (WebBookmarkStore.add(carContext, suggestion.title, suggestion.url)) {
                            CarToast.makeText(
                                carContext,
                                carContext.getString(R.string.car_bookmarks_added, suggestion.title),
                                CarToast.LENGTH_SHORT
                            ).show()
                            invalidate()
                        } else {
                            CarToast.makeText(
                                carContext,
                                carContext.getString(R.string.car_bookmarks_invalid),
                                CarToast.LENGTH_SHORT
                            ).show()
                        }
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
                    .setOnClickListener { screenManager.push(CarBookmarksScreen(carContext, page + 1)) }
                    .build()
            )
        }

        return ListTemplate.Builder()
            .setHeader(
                Header.Builder()
                    .setTitle(carContext.getString(R.string.car_bookmarks_title))
                    .setStartHeaderAction(Action.BACK)
                    .build()
            )
            .setSingleList(list.build())
            .build()
    }

    private fun host(url: String): String =
        runCatching { Uri.parse(url).host ?: url }.getOrDefault(url)
}
