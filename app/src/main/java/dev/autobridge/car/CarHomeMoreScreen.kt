package dev.autobridge.car

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SectionedItemList
import androidx.car.app.model.Template
import dev.autobridge.R
import dev.autobridge.library.HomeSection

/**
 * Secondary destinations kept one tap away from the compact home menu.
 *
 * The home menu itself carries only the six primary cards. Everything else is reached from here,
 * and because those cards are drawn on the car surface — which a rotary controller cannot focus —
 * this host-drawn list is also what keeps every feature reachable without touch. That is why the
 * six primary sections are repeated here rather than left out.
 *
 * ## Why this is grouped, and in this order
 *
 * It used to be one flat list in [HomeSection] order: the library sections, then the tools, then
 * the primary six. Head units cap a list at a handful of rows (commonly six — see [CarListPaging]),
 * so the first page was Folders, Favorites, Playlists, Gallery, Weather, and Mirror — the feature
 * this app exists for — sat on page 2 behind "Show more", with Quick Launch and Recent behind that.
 * The things a driver reaches for were the hardest to reach.
 *
 * The order is now by how often someone actually wants a thing in a car, not by where it happens to
 * sit in the enum:
 *
 *  - **[frequentGroup]** — what is already playing, Mirror, Gauges, My Car (fuel, trips, parking,
 *    weather, driving mode), Settings and the user's own shortcuts: what the home cards do not
 *    show, kept short enough to fit a six-row host's first page.
 *  - **[otherGroup]** — what was saved, the Agent, the choice of home cards and the flavor's extra tools.
 *  - **[deviceGroup]** — on-device libraries; browsing files is a parked activity.
 *  - **[contentGroup]** — last on purpose: the home cards again, kept only so the rotary controller
 *    (which cannot focus the surface-drawn cards) can still reach every section.
 *
 * Re-ranking is a one-line move of an entry between those four functions.
 */
class CarHomeMoreScreen(
    carContext: CarContext,
    private val requestSafety: () -> Unit,
    private val page: Int = 0
) : Screen(carContext) {

    private data class Entry(val title: String, @param:DrawableRes val icon: Int, val action: () -> Unit)

    /** One titled run of rows; [titleRes] is the section header the host draws above them. */
    private data class Group(@StringRes val titleRes: Int, val entries: List<Entry>)

    private fun section(s: HomeSection) =
        Entry(s.title(carContext), s.iconRes) { CarHomeNavigator.open(carContext, screenManager, s, requestSafety) }

    private fun entry(@StringRes titleRes: Int, @DrawableRes icon: Int, action: () -> Unit) =
        Entry(carContext.getString(titleRes), icon, action)

    /**
     * The bridge player, listed only while it has something to show.
     *
     * An always-present row that opens an empty player is the kind of dead entry this screen is
     * meant to avoid, and the player pushes itself to the front anyway whenever content is sent.
     */
    private fun nowPlayingEntry(): Entry? =
        dev.autobridge.bridge.AutoBridgeSessionManager.current
            .takeIf { it.source != null }
            ?.let { state ->
                Entry(
                    carContext.getString(
                        R.string.car_more_now_playing,
                        state.source?.displayTitle.orEmpty()
                    ),
                    R.drawable.ic_browser_play
                ) {
                    CarNavigation.open(screenManager, "CarBridgePlayerScreen") {
                        dev.autobridge.bridge.CarBridgePlayerScreen(carContext)
                    }
                }
            }

    private fun frequentGroup() = Group(
        R.string.car_more_group_frequent,
        listOfNotNull(
            nowPlayingEntry(),
            section(HomeSection.MIRROR),
            // Listed only while the board is switched on on the phone.
            entry(R.string.board_title, R.drawable.ic_tile_apps) {
                CarNavigation.open(screenManager, "CarWidgetBoardScreen") { CarWidgetBoardScreen(carContext, requestSafety) }
            }.takeIf { dev.autobridge.board.BoardStore.enabled(carContext) },
            // Listed only while the widget is switched on, so the menu is unchanged otherwise.
            entry(R.string.car_nav_widget_title, R.drawable.ic_menu_navigation) {
                CarNavigation.open(screenManager, "CarNavWidgetScreen") { CarNavWidgetScreen(carContext) }
            }.takeIf { dev.autobridge.navigation.Navigation.widgetsOn(dev.autobridge.navigation.NavSettings.current()) },
            // Listed only while the map or native navigation is switched on.
            entry(R.string.route_title, R.drawable.ic_menu_navigation) {
                CarNavigation.open(screenManager, "CarMapScreen") { CarMapScreen(carContext) }
            }.takeIf { dev.autobridge.navigation.route.RouteSettings.current().let { it.mapEnabled || it.routingEnabled } },
            entry(R.string.car_gauges_title, R.drawable.ic_tile_gauge) {
                CarNavigation.open(screenManager, "CarGaugesScreen") { CarGaugesScreen(carContext) }
            },
            // Everything about the vehicle and the trip lives behind this one row.
            entry(R.string.car_my_car_title, R.drawable.ic_tile_car) {
                CarNavigation.open(screenManager, "CarMyCarScreen") {
                    CarMyCarScreen(carContext, requestSafety)
                }
            },
            section(HomeSection.SETTINGS),
            // On the car, HomeSection.APPS opens CarQuickLaunchScreen — the user's own shortcuts —
            // and not the phone's installed-app list, so it carries that screen's own title.
            entry(R.string.car_quicklaunch_title, R.drawable.ic_tile_apps) {
                CarHomeNavigator.open(carContext, screenManager, HomeSection.APPS, requestSafety)
            }
        )
    )

    private fun otherGroup() = Group(
        R.string.car_more_group_other,
        listOf(
            entry(R.string.car_saved_title, R.drawable.ic_browser_bookmarks) {
                CarNavigation.open(screenManager, "CarSavedScreen") { CarSavedScreen(carContext, requestSafety) }
            },
            entry(R.string.car_more_agent, R.drawable.ic_browser_agent) {
                CarNavigation.open(screenManager, "CarAgentScreen") { CarAgentScreen(carContext) }
            },
            entry(R.string.car_home_cards_title, R.drawable.ic_tile_apps) {
                CarNavigation.open(screenManager, CarHomeCardsScreen.MARKER) { CarHomeCardsScreen(carContext) }
            }
        ) + extensions(CarExtensionEntry.Placement.TOOLS)
    )

    private fun contentGroup() = Group(
        R.string.car_more_group_content,
        // The six the home starts with, whatever cards the user chose: one swapped out is found here.
        HomeMenuItem.primary.mapNotNull { it.section?.let(::section) } +
            extensions(CarExtensionEntry.Placement.CONTENT)
    )

    /**
     * Rows the build flavor adds ([CarExtensions]): Multi-app and the browser engine choice in the
     * sideload builds, nothing in the Play build. Re-read with every template ([groups]), so a row
     * that names a current choice (the browser engine) is never stale after coming back to it.
     */
    private var extensionEntries: List<CarExtensionEntry> = emptyList()

    private fun extensions(placement: CarExtensionEntry.Placement): List<Entry> =
        extensionEntries.filter { it.placement == placement }.map { Entry(it.title, it.icon, it.action) }

    private fun deviceGroup() = Group(
        R.string.car_more_group_device,
        listOf(HomeSection.FOLDERS, HomeSection.PLAYLISTS, HomeSection.GALLERY)
            .map(::section)
    )

    private fun groups(): List<Group> {
        extensionEntries = CarExtensions.moreEntries(carContext, screenManager)
        return listOf(frequentGroup(), otherGroup(), deviceGroup(), contentGroup())
            .filter { it.entries.isNotEmpty() }
    }

    override fun onGetTemplate(): Template {
        // Paged over the flattened order, so the host's row budget is respected exactly as before.
        // Each row carries the group it came from, so the page can be re-sectioned for display.
        val flat = groups().flatMap { group -> group.entries.map { group to it } }
        val paged = CarListPaging.page(carContext, flat, page)

        val template = ListTemplate.Builder()
        var sections = 0
        var current: Group? = null
        var builder = ItemList.Builder()
        fun flush() {
            val group = current ?: return
            template.addSectionedList(
                SectionedItemList.create(builder.build(), carContext.getString(group.titleRes))
            )
            sections++
        }
        paged.items.forEach { (group, entry) ->
            if (group !== current) {
                flush()
                current = group
                builder = ItemList.Builder()
            }
            builder.addItem(
                Row.Builder().setTitle(entry.title).setImage(CarIcons.of(carContext, entry.icon))
                    .setOnClickListener { entry.action() }.build()
            )
        }
        if (paged.hasMore) {
            // Appended to the section already open rather than given one of its own: a header over
            // a lone "Show more" row reads as a category that turns out not to be there.
            builder.addItem(
                Row.Builder().setTitle(carContext.getString(R.string.car_iptv_show_more))
                    .setOnClickListener {
                        screenManager.push(CarHomeMoreScreen(carContext, requestSafety, page + 1))
                    }
                    .build()
            )
        }
        flush()
        // A ListTemplate must carry a list. Nothing above produces zero sections today, but the
        // host rejects an empty template outright, so the fallback is cheaper than the crash.
        if (sections == 0) template.setSingleList(ItemList.Builder().build())

        val title =
            if (page == 0) carContext.getString(R.string.car_more_title)
            else carContext.getString(R.string.car_more_title_paged, page + 1)
        if (carContext.carAppApiLevel >= 7) {
            template.setHeader(Header.Builder().setTitle(title).setStartHeaderAction(Action.BACK).build())
        } else {
            @Suppress("DEPRECATION")
            template.setTitle(title).setHeaderAction(Action.BACK)
        }
        return template.build()
    }
}
