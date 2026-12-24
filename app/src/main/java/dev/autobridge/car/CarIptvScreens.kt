package dev.autobridge.car

import android.content.Intent
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.CarColor
import androidx.car.app.model.ForegroundCarColorSpan
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import dev.autobridge.R
import dev.autobridge.browser.CarBrowserRuntime
import dev.autobridge.core.state.RecentActivityStore
import dev.autobridge.iptv.IptvCatalog
import dev.autobridge.iptv.ChannelQueue
import dev.autobridge.iptv.IptvCatalogData
import dev.autobridge.iptv.IptvChannelQueue
import dev.autobridge.iptv.IptvEntry
import dev.autobridge.iptv.IptvEntryType
import dev.autobridge.iptv.IptvCategory
import dev.autobridge.iptv.IptvGuide
import dev.autobridge.iptv.IptvGuideText
import dev.autobridge.iptv.IptvHealthStore
import dev.autobridge.iptv.IptvSmartGroups
import dev.autobridge.iptv.IptvHistoryStore
import dev.autobridge.iptv.IptvKind
import dev.autobridge.iptv.IptvPlayback
import dev.autobridge.iptv.IptvSource
import dev.autobridge.iptv.IptvSourceStore
import dev.autobridge.iptv.StreamPing
import dev.autobridge.library.LibraryActivity
import dev.autobridge.media.MediaPlaybackClient

/**
 * Android Auto browsing for the TV and Radio sections.
 *
 * The car templates cannot host a text field, so accounts are added on the phone; these screens
 * read the same [IptvSourceStore] and the same [IptvCatalog] cache, which means a portal already
 * loaded on the phone opens on the head unit with no second network round trip.
 *
 * Playback follows the existing split: video goes to [CarVideoScreen] (which attaches the car
 * surface to the shared MediaSession) and radio goes to the MediaSession directly, so audio keeps
 * working while the driver browses on.
 *
 * Channel rows carry the playlist's own logo through [CarChannelLogos], and a page can be checked
 * with [StreamPing] before anything is opened, so a dead or geo-blocked channel is visible as a
 * row that says so rather than as a player that spins.
 */
class CarIptvSourcesScreen(
    carContext: CarContext,
    private val kind: IptvKind
) : Screen(carContext) {
    private val title = carContext.getString(
        if (kind == IptvKind.RADIO) R.string.car_iptv_radio else R.string.car_iptv_tv
    )
    private val mediaPlayback = MediaPlaybackClient(carContext)
    private val logos = CarChannelLogos(carContext) { repaint() }

    init {
        mediaPlayback.connect(onConnected = { invalidate() }, onError = { invalidate() })
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            // The channels the driver actually picks from first — favourites and recent — are
            // checked as soon as TV / Radio opens, quietly, so a dead one has already dropped off
            // the quick rows by the time a finger reaches them.
            override fun onStart(owner: LifecycleOwner) {
                val urls = (IptvHistoryStore.favorites(carContext, kind) + IptvHistoryStore.recent(carContext, kind))
                    .filter { it.playback == IptvPlayback.STREAM }
                    .map { it.url }
                CarIptvCheck.start(carContext, urls, quiet = true) { repaint() }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                logos.stop()
                mediaPlayback.disconnect()
            }
        })
    }

    private fun repaint() {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) invalidate()
    }

    /**
     * Favourite and recent channels as rows that play straight away, at the top of the list.
     * Few enough to stay inside the host's list limit while driving, so a channel the driver
     * watches every day is one tap away instead of a scroll the host locks.
     */
    private fun addQuickRows(list: ItemList.Builder) {
        val favorites = IptvHistoryStore.favorites(carContext, kind)
        val quick = IptvChannelQueue.quick(favorites, IptvHistoryStore.recent(carContext, kind), CarIptvCheck::isDead)
        quick.forEach { item ->
            val favorite = favorites.any { it.url == item.url }
            val row = Row.Builder()
                .setTitle(item.title)
                .addText(
                    carContext.getString(
                        if (favorite) R.string.car_iptv_favourite else R.string.car_iptv_recent
                    )
                )
                .setOnClickListener {
                    CarIptvPlayback.play(
                        this, carContext, mediaPlayback, item.title, item.url, item.kind,
                        item.playback, IptvChannelQueue.aroundItems(quick, item, CarIptvCheck::isDead)
                    )
                }
            row.setImage(logos.icon(item.logo) ?: CarIcons.forKind(carContext, item.kind), Row.IMAGE_TYPE_SMALL)
            list.addItem(row.build())
        }
    }

    /**
     * Radio-only landing row into the category browse screen. Nothing is added for TV. A single
     * row (not five) keeps this un-paged landing inside the host's list limit; the five categories
     * live one tap away.
     */
    private fun addRadioQuickEntries(list: ItemList.Builder) {
        if (kind != IptvKind.RADIO) return
        list.addItem(
            Row.Builder()
                .setTitle(carContext.getString(R.string.car_radio_browse_categories))
                .setImage(CarIcons.of(carContext, R.drawable.ic_radio_list))
                .setBrowsable(true)
                .setOnClickListener { screenManager.push(CarRadioCategoriesScreen(carContext)) }
                .build()
        )
        list.addItem(
            Row.Builder()
                .setTitle(carContext.getString(R.string.radio_songs_title))
                .setImage(CarIcons.of(carContext, R.drawable.ic_browser_music))
                .setBrowsable(true)
                .setOnClickListener { screenManager.push(CarRadioSongsScreen(carContext)) }
                .build()
        )
    }

    override fun onGetTemplate(): Template {
        val sources = IptvSourceStore.list(carContext, kind)
        if (sources.isEmpty()) {
            return MessageTemplate.Builder(
                carContext.getString(R.string.car_iptv_no_source, title)
            )
                .setHeader(Header.Builder().setTitle(title).setStartHeaderAction(Action.BACK).build())
                .addAction(
                    Action.Builder().setTitle(carContext.getString(R.string.car_iptv_open_on_phone))
                        .setOnClickListener { openOnPhone() }
                        .build()
                )
                .apply {
                    // The online search needs no source, so a driver with none can still find a station.
                    if (kind == IptvKind.RADIO) {
                        addAction(
                            Action.Builder().setTitle(carContext.getString(R.string.radio_search))
                                .setOnClickListener { screenManager.push(CarRadioSearchScreen(carContext)) }
                                .build()
                        )
                    }
                }
                .build()
        }

        logos.beginTemplate()
        val list = ItemList.Builder()
        addRadioQuickEntries(list)
        addQuickRows(list)
        val recent = IptvHistoryStore.recent(carContext, kind)
        if (recent.isNotEmpty()) {
            list.addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_iptv_recent))
                    .addText(
                        carContext.resources.getQuantityString(
                            R.plurals.car_iptv_items, recent.size, recent.size
                        )
                    )
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(CarIptvRecentScreen(carContext, kind)) }
                    .build()
            )
        }
        sources.forEach { source ->
            val cached = IptvCatalog.cached(source.id)
            list.addItem(
                Row.Builder()
                    .setTitle(source.name)
                    .addText(
                        when {
                            IptvCatalog.isLoading(source.id) ->
                                carContext.getString(R.string.car_iptv_loading)
                            cached != null -> carContext.resources.getQuantityString(
                                R.plurals.car_iptv_entries,
                                cached.entries.size,
                                cached.entries.size
                            )
                            else -> carContext.getString(R.string.car_iptv_tap_to_load)
                        }
                    )
                    .setBrowsable(true)
                    .setOnClickListener { openSource(source) }
                    .build()
            )
        }

        return ListTemplate.Builder()
            .setHeader(
                Header.Builder()
                    .setTitle(title)
                    .setStartHeaderAction(Action.BACK)
                    .apply {
                        // Radio search covers every source and radio-browser, so it sits on the landing page.
                        if (kind == IptvKind.RADIO) {
                            addEndHeaderAction(
                                Action.Builder()
                                    .setIcon(CarIcons.of(carContext, CarIcons.SEARCH))
                                    .setOnClickListener { screenManager.push(CarRadioSearchScreen(carContext)) }
                                    .build()
                            )
                        }
                    }
                    .build()
            )
            .setSingleList(list.build())
            .build()
    }

    private fun openSource(source: IptvSource) {
        IptvCatalog.cached(source.id)?.let { data ->
            screenManager.push(CarIptvCategoriesScreen(carContext, source, data))
            return
        }
        CarToast.makeText(
            carContext,
            carContext.getString(R.string.car_iptv_loading_named, source.name),
            CarToast.LENGTH_SHORT
        ).show()
        IptvCatalog.load(carContext, source) { result ->
            when (result) {
                is IptvCatalog.Result.Ready ->
                    screenManager.push(CarIptvCategoriesScreen(carContext, source, result.data))
                is IptvCatalog.Result.Failed ->
                    CarToast.makeText(carContext, result.message, CarToast.LENGTH_LONG).show()
            }
            invalidate()
        }
        invalidate()
    }

    private fun openOnPhone() {
        val section = if (kind == IptvKind.RADIO) LibraryActivity.Section.RADIO else LibraryActivity.Section.TV
        runCatching {
            carContext.startActivity(
                LibraryActivity.intent(carContext, section).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            CarToast.makeText(
                carContext,
                carContext.getString(R.string.car_iptv_continue_on_phone),
                CarToast.LENGTH_LONG
            ).show()
        }.onFailure {
            CarToast.makeText(
                carContext,
                carContext.getString(R.string.car_iptv_phone_screen_failed),
                CarToast.LENGTH_SHORT
            ).show()
        }
    }
}

/**
 * Categories inside one source, led by the groups AutoBridge works out itself: the channels whose
 * last attempt failed, then [IptvSmartGroups] ("News · 12"). Large accounts are paged by
 * [CarListPaging]; the extra rows are paged with the categories so a page never overflows the host.
 */
class CarIptvCategoriesScreen(
    carContext: CarContext,
    private val source: IptvSource,
    private val data: IptvCatalogData,
    private val page: Int = 0
) : Screen(carContext) {
    private sealed interface Item {
        data class Broken(val entries: List<IptvEntry>) : Item
        data class Smart(val group: IptvSmartGroups.Group) : Item
        data class Category(val category: IptvCategory) : Item
    }

    override fun onGetTemplate(): Template {
        val broken = IptvHealthStore.brokenAmong(data.entries)
        val items = listOfNotNull<Item>(broken.takeIf { it.isNotEmpty() }?.let { Item.Broken(it) }) +
            data.smartGroups.map { Item.Smart(it) } +
            data.categories.map { Item.Category(it) }
        val paged = CarListPaging.page(carContext, items, page)
        val list = ItemList.Builder()
        paged.items.forEach { item -> list.addItem(row(item)) }
        if (paged.hasMore) {
            list.addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_iptv_show_more))
                    .setBrowsable(true)
                    .setOnClickListener {
                        screenManager.push(CarIptvCategoriesScreen(carContext, source, data, page + 1))
                    }
                    .build()
            )
        }
        return ListTemplate.Builder()
            .setHeader(
                Header.Builder()
                    .setTitle(source.name)
                    .setStartHeaderAction(Action.BACK)
                    .addEndHeaderAction(
                        Action.Builder()
                            .setIcon(CarIcons.of(carContext, CarIcons.SEARCH))
                            .setOnClickListener {
                                screenManager.push(
                                    if (source.kind == IptvKind.RADIO) CarRadioSearchScreen(carContext)
                                    else CarIptvSearchScreen(carContext, source, data)
                                )
                            }
                            .build()
                    )
                    .build()
            )
            .setSingleList(list.build())
            .build()
    }

    private fun row(item: Item): Row {
        val (title, entries) = when (item) {
            is Item.Broken -> carContext.getString(R.string.health_not_working_title) to item.entries
            is Item.Smart -> IptvGuideText.smartLabel(carContext, item.group.kind) to item.group.entries
            is Item.Category -> item.category.name to null
        }
        val count = entries?.size ?: (item as Item.Category).category.count
        val countText = carContext.resources.getQuantityString(R.plurals.car_iptv_entries, count, count)
        val builder = Row.Builder()
            .setTitle(title)
            // The not-working group's count reads in red, like the rows inside it.
            .addText(if (item is Item.Broken) red(countText) else countText)
            .setBrowsable(true)
            .setOnClickListener {
                val shown = entries ?: data.entriesIn((item as Item.Category).category.id)
                screenManager.push(CarIptvEntriesScreen(carContext, source, shown, title))
            }
        // The groups AutoBridge made itself read apart from the provider's own categories.
        if (item is Item.Smart) builder.addText(carContext.getString(R.string.smart_groups))
        return builder.build()
    }

    private fun red(text: String): CharSequence = SpannableString(text).apply {
        setSpan(ForegroundCarColorSpan.create(CarColor.RED), 0, text.length, Spanned.SPAN_INCLUSIVE_EXCLUSIVE)
    }
}

/** Channels, movies or episodes in one category, with playback and favourite toggling. */
class CarIptvEntriesScreen(
    carContext: CarContext,
    private val source: IptvSource,
    private val entries: List<IptvEntry>,
    private val title: String,
    private val page: Int = 0,
    /**
     * Guide mode: tapping a live channel opens its full-day programme guide
     * ([CarChannelGuideScreen]) instead of playing it. Reached from the guide row at the top of the
     * ordinary list, so that list keeps its tap-to-play.
     */
    private val guideMode: Boolean = false
) : Screen(carContext) {
    private val mediaPlayback = MediaPlaybackClient(carContext)
    private val logos = CarChannelLogos(carContext) { repaint() }
    private var autoChecked = false

    init {
        mediaPlayback.connect(onConnected = { invalidate() }, onError = { invalidate() })
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            // The driver should not have to ask whether a channel still works, so the page checks
            // itself once when it opens. Paging to the next screenful is a new screen, and checks
            // itself in turn; coming back to this one does not, because the answers are cached.
            override fun onStart(owner: LifecycleOwner) {
                if (autoChecked) return
                autoChecked = true
                CarIptvCheck.start(
                    carContext,
                    CarIptvCheck.urls(CarListPaging.page(carContext, entries, page).items),
                    quiet = true
                ) { repaint() }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                logos.stop()
                mediaPlayback.disconnect()
            }
        })
    }

    override fun onGetTemplate(): Template {
        val paged = CarListPaging.page(carContext, entries, page)
        // The logo budget is per template, so it starts over for the rows about to be built.
        logos.beginTemplate()
        val list = ItemList.Builder()
        // Pages are cut from the full category, and dead channels are dropped only from the page
        // in view, so a check landing mid-scroll never moves a channel onto another page.
        val shown = paged.items.filterNot { CarIptvCheck.isDead(it.url) }
        // Now and next for the live channels in view; each answer repaints as it lands.
        IptvGuide.load(carContext, source, shown) { repaint() }
        // The way into the full-day guide, at the top of the first page only.
        if (page == 0) guideRow()?.let { list.addItem(it) }
        shown.forEach { entry ->
            val favorite = entry.url.isNotBlank() && IptvHistoryStore.isFavorite(carContext, entry.url)
            val guide = IptvGuide.nowNext(source, entry)
            val row = Row.Builder()
                .setTitle(entry.title)
                .addText(
                    listOfNotNull(
                        IptvGuideText.now(carContext, guide),
                        entry.subtitle.takeIf { it.isNotBlank() },
                        carContext.getString(R.string.car_iptv_opens_in_browser)
                            .takeIf { entry.isWebPage },
                        carContext.getString(R.string.car_iptv_favourite).takeIf { favorite },
                        carContext.getString(R.string.car_iptv_catchup)
                            .takeIf { entry.supportsCatchup }
                    ).joinToString(" • ")
                        .ifBlank { carContext.getString(R.string.car_iptv_tap_to_play) }
                )
                .setBrowsable(entry.isSeriesFolder || (guideMode && entry.type == IptvEntryType.LIVE))
                .setOnClickListener {
                    if (guideMode && entry.type == IptvEntryType.LIVE) {
                        screenManager.push(CarChannelGuideScreen(carContext, source, entry, entries))
                    } else {
                        open(entry)
                    }
                }
            row.setImage(logos.icon(entry.logo) ?: CarIcons.forKind(carContext, source.kind), Row.IMAGE_TYPE_SMALL)
            // A full-list row may carry two lines of text: the channel's health and what is next.
            CarIptvCheck.secondLine(carContext, entry.url, IptvGuideText.next(carContext, guide))
                ?.let { row.addText(it) }
            list.addItem(row.build())
        }
        CarIptvCheck.hiddenRow(carContext, paged.items.size - shown.size)?.let { list.addItem(it) }
        if (paged.hasMore) {
            list.addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_iptv_show_more))
                    .setBrowsable(true)
                    .setOnClickListener {
                        screenManager.push(
                            CarIptvEntriesScreen(carContext, source, entries, title, page + 1, guideMode)
                        )
                    }
                    .build()
            )
        }
        return ListTemplate.Builder()
            .setHeader(
                Header.Builder()
                    .setTitle(if (guideMode) carContext.getString(R.string.guide_title) else title)
                    .setStartHeaderAction(Action.BACK)
                    .apply {
                        // Only the page in front of the driver is checked - a category can hold
                        // thousands of channels, and the answers would be stale before they land.
                        CarIptvCheck.action(carContext, CarIptvCheck.urls(paged.items)) { repaint() }
                            ?.let { addEndHeaderAction(it) }
                    }
                    .build()
            )
            .setSingleList(list.build())
            .build()
    }

    /**
     * The row that opens the programme guide: the same channels in [guideMode], where a tap shows a
     * channel's full-day guide. A list row rather than a header action, so it is unaffected by the
     * header's action limit, and offered only in the ordinary list and only when a channel here is
     * live (movies and series folders have no now/next guide).
     */
    private fun guideRow(): Row? {
        if (guideMode || entries.none { it.type == IptvEntryType.LIVE }) return null
        return Row.Builder()
            .setTitle(carContext.getString(R.string.car_guide_browse))
            .setBrowsable(true)
            .setOnClickListener {
                screenManager.push(
                    CarIptvEntriesScreen(
                        carContext, source, entries,
                        carContext.getString(R.string.guide_title), page = 0, guideMode = true
                    )
                )
            }
            .build()
    }

    /** A logo or a check result landed: push a template only while this screen is really up. */
    private fun repaint() {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) invalidate()
    }

    private fun open(entry: IptvEntry) {
        if (entry.isSeriesFolder) {
            CarToast.makeText(
                carContext,
                carContext.getString(R.string.car_iptv_loading_named, entry.title),
                CarToast.LENGTH_SHORT
            ).show()
            IptvCatalog.loadEpisodes(source, entry) { episodes ->
                if (episodes.isEmpty()) {
                    CarToast.makeText(
                        carContext,
                        carContext.getString(R.string.car_iptv_no_episodes),
                        CarToast.LENGTH_SHORT
                    ).show()
                } else {
                    screenManager.push(
                        CarIptvEntriesScreen(carContext, source, episodes, entry.title)
                    )
                }
            }
            return
        }
        IptvHistoryStore.recordPlayback(carContext, source, entry)
        CarIptvPlayback.play(
            this, carContext, mediaPlayback, entry.title, entry.url, source.kind, entry.playback,
            IptvChannelQueue.around(entries, entry, CarIptvCheck::isDead)
        )
    }
}

/**
 * One live channel's whole day: a row to play it, then the loaded guide — the programme on now
 * (marked) and every listing after it, which the channel row's one-line now/next cannot give.
 *
 * Reached from a channel in [CarIptvEntriesScreen]'s guide mode. The listings come from the same
 * [IptvGuide] cache the rows read, so a channel already showing a now/next line fills at once; the
 * one channel's guide is still requested in case it was not fetched yet, and the screen redraws
 * when it lands.
 */
class CarChannelGuideScreen(
    carContext: CarContext,
    private val source: IptvSource,
    private val entry: IptvEntry,
    private val siblings: List<IptvEntry>,
) : Screen(carContext) {
    private val mediaPlayback = MediaPlaybackClient(carContext)

    /** A day holds well under this; the cap only guards against a guide that lists far too much. */
    private val maxRows = 60

    init {
        mediaPlayback.connect(onConnected = { invalidate() }, onError = { invalidate() })
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                IptvGuide.load(carContext, source, listOf(entry)) { repaint() }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                mediaPlayback.disconnect()
            }
        })
    }

    override fun onGetTemplate(): Template {
        val now = System.currentTimeMillis()
        val schedule = IptvGuide.schedule(source, entry, now).take(maxRows)
        val list = ItemList.Builder()
        list.addItem(
            Row.Builder()
                .setTitle(carContext.getString(R.string.car_guide_play))
                .setOnClickListener {
                    IptvHistoryStore.recordPlayback(carContext, source, entry)
                    CarIptvPlayback.play(
                        this, carContext, mediaPlayback, entry.title, entry.url, source.kind, entry.playback,
                        IptvChannelQueue.around(siblings, entry, CarIptvCheck::isDead)
                    )
                }
                .build()
        )
        if (schedule.isEmpty()) {
            list.addItem(Row.Builder().setTitle(carContext.getString(R.string.guide_empty)).build())
        } else {
            schedule.forEach { programme ->
                val onNow = IptvGuideText.isOnNow(programme, now)
                val time = IptvGuideText.timeRange(carContext, programme)
                val second: CharSequence = if (onNow) {
                    val label = "$time  •  ${carContext.getString(R.string.guide_on_now)}"
                    SpannableString(label).apply {
                        setSpan(ForegroundCarColorSpan.create(CarColor.GREEN), 0, label.length, Spanned.SPAN_INCLUSIVE_EXCLUSIVE)
                    }
                } else {
                    time
                }
                list.addItem(Row.Builder().setTitle(programme.title).addText(second).build())
            }
        }
        return ListTemplate.Builder()
            .setHeader(
                Header.Builder()
                    .setTitle(entry.title)
                    .setStartHeaderAction(Action.BACK)
                    .build()
            )
            .setSingleList(list.build())
            .build()
    }

    private fun repaint() {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) invalidate()
    }
}

/** Replay list backed by [IptvHistoryStore], so a channel restarts without reloading the portal. */
class CarIptvRecentScreen(carContext: CarContext, private val kind: IptvKind) : Screen(carContext) {
    private val mediaPlayback = MediaPlaybackClient(carContext)
    private val logos = CarChannelLogos(carContext) { repaint() }
    private var autoChecked = false

    init {
        mediaPlayback.connect(onConnected = { invalidate() }, onError = { invalidate() })
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                if (autoChecked) return
                autoChecked = true
                val items = IptvHistoryStore.recent(carContext, kind)
                    .filter { it.playback == IptvPlayback.STREAM }
                CarIptvCheck.start(carContext, items.map { it.url }, quiet = true) { repaint() }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                logos.stop()
                mediaPlayback.disconnect()
            }
        })
    }

    override fun onGetTemplate(): Template {
        val all = IptvHistoryStore.recent(carContext, kind)
        val items = all.filterNot { CarIptvCheck.isDead(it.url) }
        logos.beginTemplate()
        val list = ItemList.Builder()
        items.forEach { item ->
            val row = Row.Builder()
                .setTitle(item.title)
                .addText(item.type.name.lowercase().replaceFirstChar { it.uppercase() })
                .setOnClickListener {
                    CarIptvPlayback.play(
                        this, carContext, mediaPlayback, item.title, item.url, item.kind,
                        item.playback, IptvChannelQueue.aroundItems(items, item, CarIptvCheck::isDead)
                    )
                }
            row.setImage(logos.icon(item.logo) ?: CarIcons.forKind(carContext, item.kind), Row.IMAGE_TYPE_SMALL)
            CarIptvCheck.secondLine(carContext, item.url, next = null)?.let { row.addText(it) }
            list.addItem(row.build())
        }
        CarIptvCheck.hiddenRow(carContext, all.size - items.size)?.let { list.addItem(it) }
        return ListTemplate.Builder()
            .setHeader(
                Header.Builder()
                    .setTitle(carContext.getString(R.string.car_iptv_recent))
                    .setStartHeaderAction(Action.BACK)
                    .apply {
                        // The replay list is where "does this still work?" matters most: these are
                        // the channels the driver already chose once.
                        val urls = all.filter { it.playback == IptvPlayback.STREAM }.map { it.url }
                        CarIptvCheck.action(carContext, urls) { repaint() }
                            ?.let { addEndHeaderAction(it) }
                    }
                    .build()
            )
            .setSingleList(list.build())
            .build()
    }

    private fun repaint() {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) invalidate()
    }
}

/**
 * The "check this page" header action, and the reading of one result, shared by every car screen
 * that lists channels.
 *
 * A head unit cannot show a progress bar inside a list, so the run reports itself the way the car
 * reports everything else: a toast when it starts, a toast with the tally when it finishes, and
 * the rows filling in with [StreamPing]'s cached answers in between.
 */
internal object CarIptvCheck {
    /** The addresses on a page worth probing: a folder and a watch page are not streams. */
    fun urls(entries: List<IptvEntry>): List<String> = entries
        .filter { !it.isSeriesFolder && !it.isWebPage && it.url.isNotBlank() }
        .map { it.url }

    /**
     * The icon-only end header action that re-checks [urls], or null when there is nothing to
     * check. Icon-only is not a style choice: a header action may carry no custom title (see
     * [CarIcons]).
     *
     * The page has already checked itself by the time this is tappable, so the action forgets the
     * remembered answers first - otherwise, inside the freshness window, it would hand back
     * exactly what is already on the rows and look like a button that does nothing.
     */
    fun action(carContext: CarContext, urls: List<String>, repaint: () -> Unit): Action? {
        val checkable = urls.filter { it.isNotBlank() }.distinct()
        if (checkable.isEmpty()) return null
        return Action.Builder()
            .setIcon(CarIcons.of(carContext, CarIcons.SIGNAL))
            .setOnClickListener {
                StreamPing.forget(checkable)
                start(carContext, checkable, quiet = false, repaint = repaint)
            }
            .build()
    }

    /**
     * A channel row's second line: this session's check result, or failing that the remembered
     * failure ("Not working · 3 h ago") in red, followed by [next] from the guide. Null when there
     * is nothing to say. The coloured part keeps its colour; the guide part stays plain.
     */
    fun secondLine(carContext: CarContext, url: String, next: String?): CharSequence? {
        val health: CharSequence? = StreamPing.cached(url)?.let { text(carContext, it) }
            ?: IptvHealthStore.broken(url)?.let { record ->
                val label = IptvGuideText.broken(carContext, record)
                SpannableString(label).apply {
                    setSpan(ForegroundCarColorSpan.create(CarColor.RED), 0, label.length, Spanned.SPAN_INCLUSIVE_EXCLUSIVE)
                }
            }
        if (health == null) return next
        if (next == null) return health
        return SpannableStringBuilder(health).append(" • ").append(next)
    }

    /**
     * The row-sized reading of [result], in the language the car is running in and in the colour
     * the result deserves: green answered, amber slow or unknown, red refused or silent.
     *
     * A host honours `ForegroundCarColorSpan` on row text (and ignores every other span), which is
     * the only way an app colours anything inside a template it does not draw itself.
     */
    /** The check found [url] unreachable: the "not responding" rows, which are left off the lists. */
    fun isDead(url: String): Boolean = StreamPing.cached(url) is StreamPing.Result.Unreachable

    /** A plain row saying how many dead channels this list is not showing, or null for none. */
    fun hiddenRow(carContext: CarContext, count: Int): Row? =
        if (count <= 0) null else Row.Builder()
            .setTitle(carContext.getString(R.string.car_iptv_hidden_dead, count))
            .build()

    fun text(carContext: CarContext, result: StreamPing.Result): CharSequence {
        val label = when (result) {
            is StreamPing.Result.Alive ->
                carContext.getString(R.string.car_iptv_ping_ms, result.millis)
            is StreamPing.Result.Refused ->
                carContext.getString(R.string.car_iptv_ping_http, result.status)
            is StreamPing.Result.Unreachable ->
                carContext.getString(R.string.car_iptv_ping_dead)
            StreamPing.Result.Unsupported ->
                carContext.getString(R.string.car_iptv_ping_unsupported)
        }
        val color = when (StreamPing.tone(result)) {
            StreamPing.Tone.GOOD -> CarColor.GREEN
            StreamPing.Tone.SLOW -> CarColor.YELLOW
            StreamPing.Tone.BAD -> CarColor.RED
        }
        return SpannableString(label).apply {
            setSpan(
                ForegroundCarColorSpan.create(color), 0, label.length,
                Spanned.SPAN_INCLUSIVE_EXCLUSIVE
            )
        }
    }

    /**
     * Runs the check. [quiet] is the automatic pass a list makes when it opens: it is work the
     * driver did not ask for, so it says nothing and shows itself only as colour on the rows.
     *
     * The automatic pass stops at [AUTO_LIMIT] addresses. A host can allow a hundred rows in one
     * list, and probing all of them on the way past a category is traffic nobody asked for; the
     * header action still covers the whole page on request.
     */
    fun start(
        carContext: CarContext,
        urls: List<String>,
        quiet: Boolean,
        repaint: () -> Unit
    ) {
        val checkable = urls.filter { it.isNotBlank() }.distinct()
            .let { if (quiet) it.take(AUTO_LIMIT) else it }
        if (checkable.isEmpty()) return
        StreamPing.checkAll(checkable) { progress ->
            repaint()
            if (progress.done && !quiet) {
                CarToast.makeText(
                    carContext,
                    carContext.getString(
                        R.string.car_iptv_ping_done, progress.alive, progress.total
                    ),
                    CarToast.LENGTH_LONG
                ).show()
            }
        }
        if (quiet) return
        CarToast.makeText(
            carContext,
            carContext.getString(R.string.car_iptv_ping_started, checkable.size),
            CarToast.LENGTH_SHORT
        ).show()
    }

    /** What the automatic pass checks: about two screenfuls on a roomy head unit. */
    private const val AUTO_LIMIT = 24
}

/**
 * One playback entry point for every IPTV car screen: radio stays on the MediaSession so audio
 * survives further browsing, while TV takes over the car surface through [CarVideoScreen].
 *
 * A channel whose playlist entry is a YouTube or Twitch page takes a third route — the car browser
 * — because no media player can open a watch page. The browser keeps its own parked-state gate.
 */
internal object CarIptvPlayback {
    fun play(
        screen: Screen,
        carContext: CarContext,
        mediaPlayback: MediaPlaybackClient,
        title: String,
        url: String,
        kind: IptvKind,
        playback: IptvPlayback = IptvPlayback.STREAM,
        queue: ChannelQueue? = null,
        /** A station's logo by its stream address, carried as the queued item's artwork. */
        logoFor: (String) -> String? = { null },
    ) {
        if (url.isBlank()) {
            CarToast.makeText(
                carContext,
                carContext.getString(R.string.car_iptv_no_stream),
                CarToast.LENGTH_SHORT
            ).show()
            return
        }
        if (playback == IptvPlayback.WEB_PAGE) {
            openInCarBrowser(screen, carContext, url, title, kind)
            return
        }
        RecentActivityStore.record(
            carContext,
            RecentActivityStore.Entry(
                RecentActivityStore.Kind.MEDIA,
                title,
                carContext.getString(
                    if (kind == IptvKind.RADIO) R.string.car_iptv_radio else R.string.car_iptv_tv
                ),
                url
            )
        )
        val screens = screen.screenManager
        if (kind == IptvKind.RADIO) {
            if (!mediaPlayback.isConnected) {
                CarToast.makeText(
                    carContext,
                    carContext.getString(R.string.car_iptv_connecting),
                    CarToast.LENGTH_SHORT
                ).show()
                return
            }
            if (queue == null) {
                mediaPlayback.playPlaylist(listOf(url), 0, listOf(title), artworks = listOf(logoFor(url)))
            } else {
                mediaPlayback.playPlaylist(
                    queue.channels.map { it.url }, queue.startIndex, queue.channels.map { it.title },
                    artworks = queue.channels.map { logoFor(it.url) }
                )
            }
            // Radio now playing is the surface-drawn large station display; a host below Car API 5
            // (no surface taps) is sent on to the template CarNowPlayingScreen by that screen itself.
            screens.push(CarRadioNowPlayingScreen(carContext))
        } else {
            CarVideoLauncher.open(screens, carContext, url, title, queue)
        }
    }

    private fun openInCarBrowser(
        screen: Screen,
        carContext: CarContext,
        url: String,
        title: String,
        kind: IptvKind
    ) {
        RecentActivityStore.record(
            carContext,
            RecentActivityStore.Entry(
                RecentActivityStore.Kind.BROWSER, title,
                carContext.getString(
                    if (kind == IptvKind.RADIO) R.string.car_iptv_radio else R.string.car_iptv_tv
                ),
                url
            )
        )
        // The renderer is session-scoped, so loading through it works whether the browser screen is
        // about to be created or is already open further down the stack.
        CarBrowserRuntime.renderer(carContext).load(url)
        CarNavigation.open(screen.screenManager, "CarBrowserScreen") { CarBrowserScreen(carContext) }
    }
}
