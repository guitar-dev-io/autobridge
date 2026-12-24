package dev.autobridge.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SectionedItemList
import androidx.car.app.model.Template
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import dev.autobridge.R
import dev.autobridge.entertainment.WebBookmark
import dev.autobridge.entertainment.WebBookmarkStore
import dev.autobridge.iptv.IptvHistoryStore
import dev.autobridge.iptv.IptvKind
import dev.autobridge.media.MediaPlaybackClient

/**
 * The Favorites tile: starred TV/Radio channels plus saved web pages in one place.
 *
 * Both lists already exist ([IptvHistoryStore] and [WebBookmarkStore]); this screen only composes
 * them, so starring a channel on the phone shows up here without any extra sync step.
 */
class CarFavoritesScreen(carContext: CarContext, private val page: Int = 0) : Screen(carContext) {
    private val mediaPlayback = MediaPlaybackClient(carContext)
    private val logos = CarChannelLogos(carContext) {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) invalidate()
    }

    init {
        mediaPlayback.connect(onConnected = { invalidate() }, onError = { invalidate() })
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                logos.stop()
                mediaPlayback.disconnect()
            }
        })
    }

    override fun onGetTemplate(): Template {
        val channels = IptvHistoryStore.favorites(carContext)
        val bookmarks = WebBookmarkStore.list(carContext)
        if (channels.isEmpty() && bookmarks.isEmpty()) {
            return MessageTemplate.Builder(carContext.getString(R.string.car_favorites_empty))
                .setHeader(Header.Builder().setTitle(carContext.getString(R.string.car_favorites_title)).setStartHeaderAction(Action.BACK).build())
                .build()
        }

        // Both kinds share the host's one row limit, so they are cut into pages together.
        val paged = CarListPaging.page(carContext, channels + bookmarks, page)
        logos.beginTemplate()
        val channelRows = paged.items.filterIsInstance<IptvHistoryStore.Item>().map { channelRow(it) }
        val webRows = paged.items.filterIsInstance<WebBookmark>().map { webRow(it) }
        val more = Row.Builder()
            .setTitle(carContext.getString(R.string.car_iptv_show_more))
            .setBrowsable(true)
            .setOnClickListener { screenManager.push(CarFavoritesScreen(carContext, page + 1)) }
            .build()
            .takeIf { paged.hasMore }

        val template = ListTemplate.Builder()
            .setHeader(Header.Builder().setTitle(carContext.getString(R.string.car_favorites_title)).setStartHeaderAction(Action.BACK).build())
        val sections = listOf(
            R.string.car_favorites_channels to channelRows,
            R.string.car_favorites_web to webRows
        ).filter { it.second.isNotEmpty() }
        sections.forEachIndexed { index, (titleRes, rows) ->
            val list = ItemList.Builder()
            rows.forEach { list.addItem(it) }
            if (index == sections.lastIndex) more?.let { list.addItem(it) }
            template.addSectionedList(SectionedItemList.create(list.build(), carContext.getString(titleRes)))
        }
        return template.build()
    }

    private fun channelRow(item: IptvHistoryStore.Item): Row =
        Row.Builder()
            .setTitle(item.title)
            .setImage(logos.icon(item.logo) ?: CarIcons.forKind(carContext, item.kind), Row.IMAGE_TYPE_SMALL)
            .addText(carContext.getString(if (item.kind == IptvKind.RADIO) R.string.car_iptv_radio else R.string.car_iptv_tv))
            .setOnClickListener {
                CarIptvPlayback.play(this, carContext, mediaPlayback, item.title, item.url, item.kind)
            }
            .build()

    private fun webRow(bookmark: WebBookmark): Row =
        Row.Builder()
            .setTitle(bookmark.title)
            .setImage(CarIcons.of(carContext, R.drawable.ic_tile_web))
            .addText(bookmark.url)
            .setBrowsable(true)
            .setOnClickListener {
                val browser = CarBrowserScreen(carContext)
                browser.openUrl(bookmark.url)
                screenManager.push(browser)
            }
            .build()
}
