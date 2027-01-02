package dev.autobridge.navigation.route

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import dev.autobridge.BuildConfig
import dev.autobridge.R
import dev.autobridge.core.state.RuntimeContextStore
import dev.autobridge.diagnostics.FeatureGuard
import dev.autobridge.i18n.AppLocale
import dev.autobridge.navigation.offline.OfflineMapsActivity
import dev.autobridge.navigation.offline.OfflineNames
import dev.autobridge.navigation.offline.OfflineRegions
import dev.autobridge.navigation.search.GoogleSearch
import dev.autobridge.navigation.search.SearchMode
import dev.autobridge.navigation.offline.OfflineStatus
import dev.autobridge.navigation.provider.NavigationProviderActivity
import dev.autobridge.navigation.provider.NavigationProviders
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.SettingsUi
import dev.autobridge.ui.SystemBack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The phone side of native navigation: search for a destination, pick a route, and the settings.
 * Also the target of a shared `geo:` link.
 */
class NativeNavigationActivity : Activity() {

    companion object {
        fun intent(context: Context): Intent = Intent(context, NativeNavigationActivity::class.java)

        /** The map with its search box; this page, which has the switches, while both are off. */
        fun openMap(context: Context): Intent =
            if (RouteSettings.current().let { it.mapEnabled || it.routingEnabled }) NavigationMapActivity.intent(context)
            else intent(context)
        private const val REQUEST_LOCATION = 41
        private const val REQUEST_PICK = 42
        private const val REQUEST_GOOGLE = 43
        private const val STATE_PAGE = "page"
    }

    private val scope = MainScope()
    private var watch: Job? = null
    private var reading: Job? = null
    private var results: List<Destination> = emptyList()
    private var stops: List<Destination> = emptyList()
    private var query = ""
    private var note: String? = null
    private var showPlan = false
    private var page = Page.ROOT
    private var shownPage = Page.ROOT
    /** Where the first page was left, to come back to the same row. */
    private var rootScroll = 0
    /** Undoes [SystemBack.register]. */
    private var releaseBack: () -> Unit = {}

    /** The settings are one short list; what is set less often opens from it. */
    private enum class Page(val title: Int) {
        ROOT(R.string.route_settings_title),
        SEARCH(R.string.route_search_options),
        ROUTE(R.string.route_vehicle_group),
        VOICE(R.string.route_voice),
        MAP(R.string.route_map_car_group),
        SERVERS(R.string.route_servers_privacy)
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        super.onCreate(savedInstanceState)
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
        savedInstanceState?.getString(STATE_PAGE)?.let { page = Page.valueOf(it) }
        releaseBack = SystemBack.register(this) { goBack() }
        if (savedInstanceState == null) receive(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PAGE, page.name)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A shared place shows on the first page.
        page = Page.ROOT
        render()
        receive(intent)
    }

    /** A shared location is only filled into the search; nothing is planned until the user says so. */
    private fun receive(intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_VIEW -> {
                val place = intent.data?.toString()?.let(SharedPlace::place) ?: return
                reading?.cancel()
                forgetPrevious()
                fill(place)
                render()
            }
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                // A slow short link must not land on top of a place shared after it.
                reading?.cancel()
                reading = scope.launch {
                    val found = SharedPlace.read(text) ?: return@launch
                    // Nothing to put on this page: what it was choosing stays.
                    if (found.onlyForMaps) return@launch SharedPlaceOpener.offerMaps(this@NativeNavigationActivity, found.query)
                    forgetPrevious()
                    found.query?.let(::fill)
                    found.place?.let { results = listOf(it) }
                    render()
                }
            }
        }
    }

    /** A new place replaces what this page was choosing. A trip being driven is left alone. */
    private fun forgetPrevious() {
        query = ""
        results = emptyList()
        stops = emptyList()
        note = null
        val phase = NativeNavigation.session.state.value.phase
        if (phase == SessionPhase.ROUTING || phase == SessionPhase.PREVIEW) NativeNavigation.stop()
    }

    private fun fill(place: String) {
        query = place
        results = NominatimGeocoder.coordinates(place)?.let { listOf(Destination(it, place)) }.orEmpty()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_GOOGLE) {
            if (resultCode == RESULT_OK) GoogleSearch.chosen(this, query, data)?.let(::choose)
            return
        }
        if (requestCode != REQUEST_PICK || resultCode != RESULT_OK || data == null) return
        val point = GeoPoint(
            data.getDoubleExtra(RouteMapPickerActivity.EXTRA_LAT, Double.NaN),
            data.getDoubleExtra(RouteMapPickerActivity.EXTRA_LON, Double.NaN)
        ).takeIf { it.isValid } ?: return
        choose(Destination(point, "%.5f, %.5f".format(java.util.Locale.US, point.lat, point.lon)))
    }

    override fun onStart() {
        super.onStart()
        watch = scope.launch {
            var shown = ""
            combine(NativeNavigation.session.state, LocationFeed.fix, OfflineRegions.state, FeatureGuard.paused, OfflineNames.preparing) { state, fix, offline, paused, preparing ->
                // Redrawn when the choices change, not as the trip counts down: that would end typing.
                "${state.phase}:${state.selected}:${state.routes.size}:${state.error}:${fix == null}:${offline.installed.size}:$paused:$preparing"
            }.collect { key ->
                if (key != shown) {
                    shown = key
                    render()
                }
            }
        }
    }

    override fun onStop() {
        watch?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        releaseBack()
        scope.cancel()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        LocationFeed.retry(this)
        render()
    }

    private fun goBack() {
        if (page == Page.ROOT) return SystemBack.finishFromBack(this)
        open(Page.ROOT)
    }

    // Older devices only; the rest come through [SystemBack]. See its table.
    @Deprecated("Back is handled by SystemBack where the platform no longer calls this", ReplaceWith("goBack()"))
    @Suppress("DEPRECATION")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() = goBack()

    private fun open(next: Page) {
        if (page == Page.ROOT) rootScroll = scroller()?.scrollY ?: 0
        page = next
        render()
        if (next == Page.ROOT) scroller()?.let { it.post { it.scrollY = rootScroll } }
    }

    private fun scroller() = findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
        ?.let(AutoBridgeDesign::pageScroll)

    private fun change(transform: (RouteConfig) -> RouteConfig) {
        RouteSettings.update(this, transform)
        render()
    }

    private fun toggle(title: Int, caption: Int, on: Boolean, icon: Int = 0, transform: (RouteConfig) -> RouteConfig): View =
        SettingsUi.switchRow(this, getString(title), getString(caption), icon, checked = on) { change(transform) }

    private fun action(title: String, value: String = "", onClick: () -> Unit): View =
        SettingsUi.valueRow(this, title, value, onClick = onClick)

    /** A row that opens one of the settings pages. */
    private fun opens(next: Page, caption: Int, icon: Int): View =
        SettingsUi.row(this, getString(next.title), getString(caption), icon, AutoBridgeDesign.ACCENT) { open(next) }

    private fun render() {
        val config = RouteSettings.current()
        val body = AutoBridgeDesign.body(this)
        fun add(view: View) = body.addView(view, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = (14 * resources.displayMetrics.density).toInt()
        })
        fun card(rows: List<View>) = add(SettingsUi.card(this, rows))
        fun group(title: Int, rows: List<View>) = add(SettingsUi.group(this, getString(title), rows))

        val on = config.mapEnabled || config.routingEnabled
        when (page) {
            Page.ROOT -> root(config, on, ::add, ::card, ::group)
            Page.SEARCH -> card(searchOptions(config))
            Page.ROUTE -> card(driving(config))
            Page.VOICE -> card(voice(config))
            Page.MAP -> card(mapAndCar(config))
            Page.SERVERS -> servers(config, ::card, ::group)
        }
        val scrolled = page == shownPage
        shownPage = page
        AutoBridgeDesign.showPage(this, AutoBridgeDesign.page(
            context = this,
            header = AutoBridgeDesign.header(context = this, title = getString(page.title), subtitle = null, onBack = ::goBack),
            body = body,
            applyInsets = true
        ), keepScroll = scrolled)
    }

    private fun root(
        config: RouteConfig, on: Boolean,
        add: (View) -> Unit, card: (List<View>) -> Unit, group: (Int, List<View>) -> Unit
    ) {
        val paused = FeatureGuard.paused.value
        if (paused.isNotEmpty()) card(listOf(SettingsUi.captionRow(this, getString(R.string.guard_title), getString(R.string.guard_caption))) +
            paused.map { feature ->
                action(getString(feature.label), getString(R.string.guard_resume)) {
                    FeatureGuard.resume(this, feature)
                    render()
                }
            })
        fun fold(title: Int, open: Boolean, change: (Boolean) -> Unit) = card(listOf(action(getString(title), if (open) "−" else "+") {
            change(!open)
            render()
        }))
        // Searching, choosing and driving all happen on the map; this page is what one sets once.
        if (on) add(AutoBridgeDesign.pill(this, getString(R.string.route_open_map), primary = true) {
            startActivity(NavigationMapActivity.intent(this))
        }.apply { minimumHeight = (56 * resources.displayMetrics.density).toInt() })
        if (on && !LocationFeed.permitted(this)) {
            card(listOf(action(getString(R.string.route_need_location)) {
                val wanted = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
                requestPermissions(wanted.toTypedArray(), REQUEST_LOCATION)
            }))
        }
        if (config.routingEnabled) {
            trip(card, group)
            // Open by itself for a shared place, which lands here.
            if (NativeNavigation.session.state.value.phase == SessionPhase.IDLE) {
                val busy = query.isNotEmpty() || results.isNotEmpty() || stops.isNotEmpty()
                if (!busy) fold(R.string.route_plan_stops, showPlan) { showPlan = it }
                if (busy || showPlan) {
                    search(card, group)
                    places(group)
                }
            }
        }
        group(R.string.route_group_main, mainUse(config))
        if (!on) return
        group(R.string.search_group, searchGroup(config))
        group(R.string.route_group_customize, listOf(
            opens(Page.ROUTE, R.string.route_vehicle_group_caption, R.drawable.ic_route_whole),
            opens(Page.VOICE, R.string.route_voice_group_caption, R.drawable.ic_tile_sound),
            opens(Page.MAP, R.string.route_map_car_group_caption, R.drawable.ic_menu_map),
            opens(Page.SERVERS, R.string.route_servers_caption, R.drawable.ic_menu_storage),
        ))
    }

    /** Shown with both switches off too: this is where they are turned on again. */
    private fun mainUse(config: RouteConfig): List<View> = listOfNotNull(
        SettingsUi.choiceRow(this, getString(R.string.provider_title),
            getString(NavigationProviderActivity.label(NavigationProviders.chosen(this))),
            getString(R.string.route_provider_caption), R.drawable.ic_menu_navigation) {
            startActivity(NavigationProviderActivity.intent(this))
        },
        toggle(R.string.route_enable_routing, R.string.route_enable_routing_caption, config.routingEnabled, R.drawable.ic_route_whole) { it.copy(routingEnabled = !it.routingEnabled) },
        toggle(R.string.route_enable_map, R.string.route_enable_map_caption, config.mapEnabled, R.drawable.ic_tile_car) { it.copy(mapEnabled = !it.mapEnabled) },
        if (BuildConfig.OFFLINE_ROUTING) SettingsUi.choiceRow(this, getString(R.string.offline_title),
            OfflineStatus.here(this, LocationFeed.fix.value?.point),
            getString(R.string.route_offline_caption), R.drawable.ic_browser_download) {
            startActivity(OfflineMapsActivity.intent(this))
        } else null
    )

    private fun trip(card: (List<View>) -> Unit, group: (Int, List<View>) -> Unit) {
        val state = NativeNavigation.session.state.value
        val texts = NativeTexts(this)
        state.error?.let { error ->
            card(listOf(SettingsUi.captionRow(this, getString(R.string.route_failed), RouteStatus.error(this, error))))
        }
        note?.let { card(listOf(SettingsUi.captionRow(this, getString(R.string.route_failed), it))) }
        when (state.phase) {
            SessionPhase.IDLE -> {
                NativeNavigation.interrupted.value?.let { trip ->
                    card(listOf(
                        SettingsUi.captionRow(this, getString(if (trip.sent) R.string.route_send_waiting else R.string.route_interrupted),
                            trip.destination.label.split(", ").take(2).joinToString(", ")),
                        action(getString(if (trip.sent) R.string.route_go_sent else R.string.route_resume)) {
                            scope.launch {
                                if (!NativeNavigation.resume()) note = getString(R.string.route_no_position)
                                render()
                            }
                        },
                        action(getString(R.string.route_forget)) {
                            NativeNavigation.forgetInterrupted()
                            render()
                        }
                    ))
                }
            }
            SessionPhase.ROUTING -> card(listOf(
                SettingsUi.captionRow(this, getString(R.string.route_routing), state.destination?.label.orEmpty()),
                action(getString(R.string.route_cancel)) { NativeNavigation.stop() }
            ))
            SessionPhase.PREVIEW -> group(R.string.route_choose, state.routes.mapIndexed { index, route ->
                // First in the row: at its end a long line pushed the mark out.
                val summary = (if (index == state.selected) "● " else "○ ") + "${texts.duration(route.durationSec)} · ${texts.distance(route.distanceM)}" +
                    (if (route.hasToll) " · ${getString(R.string.route_has_toll)}" else "") +
                    OfflineStatus.source(this, route)?.let { " · $it" }.orEmpty()
                action(summary) {
                    NativeNavigation.session.select(index)
                }
            } + listOf(
                action(getString(R.string.route_start)) { NativeNavigation.start() },
                action(getString(R.string.route_cancel)) { NativeNavigation.stop() }
            ))
            SessionPhase.ACTIVE, SessionPhase.ARRIVED -> card(listOf(
                SettingsUi.captionRow(this, getString(R.string.route_running), state.destination?.label.orEmpty()),
                action(getString(R.string.route_stop)) { NativeNavigation.stop() }
            ))
        }
    }

    private fun search(card: (List<View>) -> Unit, group: (Int, List<View>) -> Unit) {
        val input = EditText(this).apply {
            setText(query)
            hint = getString(R.string.route_search_hint)
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            inputType = InputType.TYPE_CLASS_TEXT
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEARCH) run(text.toString())
                id == EditorInfo.IME_ACTION_SEARCH
            }
            doAfterChange { query = it }
        }
        card(listOf(SettingsUi.captionRow(this, getString(R.string.route_car),
            getString(if (RuntimeContextStore.context.value.connected) R.string.route_car_connected else R.string.route_car_waiting))))
        card(listOfNotNull(input, action(getString(R.string.route_search)) { run(input.text.toString()) },
            action(getString(R.string.search_google)) {
                GoogleSearch.open(this, query, LocationFeed.fix.value?.point, REQUEST_GOOGLE)
            }.takeIf { RouteSettings.current().searchMode != SearchMode.OSM },
            action(getString(R.string.route_pick_on_map)) {
                startActivityForResult(Intent(this, RouteMapPickerActivity::class.java), REQUEST_PICK)
            }))
        if (stops.isNotEmpty()) group(R.string.route_stops, stops.map { stop ->
            action(stop.label, getString(R.string.route_remove)) {
                stops = stops - stop
                render()
            }
        })
        if (results.isNotEmpty()) group(R.string.route_results, results.map { place ->
            action(place.label) { choose(place) }
        })
    }

    private fun EditText.doAfterChange(onChange: (String) -> Unit) {
        addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = onChange(s?.toString().orEmpty())
        })
    }

    private fun run(text: String) {
        query = text
        note = null
        scope.launch {
            try {
                val found = NativeNavigation.places.search(text, LocationFeed.fix.value?.point)
                results = found.places.map { it.place }
                note = if (results.isEmpty()) getString(R.string.route_no_results) else if (found.offline) getString(R.string.search_offline) else null
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutingException) {
                note = RouteStatus.searchError(this@NativeNavigationActivity, error.error)
            }
            render()
        }
    }

    private fun choose(place: Destination) {
        val options = listOf(
            R.string.route_go, R.string.route_send_to_car, R.string.route_add_stop, R.string.route_save_favorite,
            R.string.route_save_home, R.string.route_save_work
        )
        AlertDialog.Builder(this)
            .setTitle(place.label)
            .setItems(options.map { getString(it) }.toTypedArray()) { _, which ->
                when (options[which]) {
                    R.string.route_go -> go(place)
                    R.string.route_send_to_car -> send(place)
                    R.string.route_add_stop -> stops = stops + place
                    R.string.route_save_favorite -> SavedPlaces.addFavorite(this, place)
                    R.string.route_save_home -> SavedPlaces.setHome(this, place)
                    R.string.route_save_work -> SavedPlaces.setWork(this, place)
                }
                render()
            }
            .show()
    }

    private fun go(place: Destination) = NavigationProviders.go(this, place, stops) { plan(place) }

    private fun plan(place: Destination) {
        note = null
        scope.launch {
            if (!NativeNavigation.plan(place, stops)) {
                note = getString(R.string.route_no_position)
                render()
            }
        }
    }

    private fun send(place: Destination) {
        val connected = RuntimeContextStore.context.value.connected
        scope.launch {
            val sent = NativeNavigation.sendToCar(place, stops, connected)
            note = if (sent) null else getString(R.string.route_no_position)
            if (sent) Toast.makeText(this@NativeNavigationActivity,
                if (connected) R.string.route_send_done else R.string.route_send_waiting, Toast.LENGTH_LONG).show()
            render()
        }
    }

    private fun places(group: (Int, List<View>) -> Unit) {
        val rows = buildList {
            SavedPlaces.home(this@NativeNavigationActivity)?.let { home -> add(action(getString(R.string.route_home), home.label) { choose(home) }) }
            SavedPlaces.work(this@NativeNavigationActivity)?.let { work -> add(action(getString(R.string.route_work), work.label) { choose(work) }) }
            SavedPlaces.favorites(this@NativeNavigationActivity).forEach { place ->
                add(action(place.label, getString(R.string.route_remove)) {
                    SavedPlaces.removeFavorite(this@NativeNavigationActivity, place)
                    render()
                }.also { row -> row.setOnLongClickListener { choose(place); true } })
                add(action("→ ${place.label}") { choose(place) })
            }
            SavedPlaces.recent(this@NativeNavigationActivity).forEach { place -> add(action(place.label) { choose(place) }) }
        }
        if (rows.isNotEmpty()) group(R.string.route_saved_places, rows)
    }

    private fun servers(config: RouteConfig, card: (List<View>) -> Unit, group: (Int, List<View>) -> Unit) {
        group(R.string.route_group_server, listOf(
            action(getString(R.string.route_endpoint), config.endpoint.ifEmpty { getString(R.string.route_not_set) }) {
                edit(R.string.route_endpoint, config.endpoint) { value -> setEndpoint(value) }
            },
            action(getString(R.string.route_use_demo)) {
                AlertDialog.Builder(this)
                    .setMessage(getString(R.string.route_demo_warning, ValhallaRoutingProvider.hostOf(RouteConfig.PUBLIC_DEMO)))
                    .setPositiveButton(android.R.string.ok) { _, _ -> change { it.copy(endpoint = RouteConfig.PUBLIC_DEMO) } }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            },
            action(getString(R.string.route_geocoder), ValhallaRoutingProvider.hostOf(config.geocoder).orEmpty()) {
                edit(R.string.route_geocoder, config.geocoder) { value -> change { it.copy(geocoder = value.ifEmpty { RouteConfig.DEFAULT_GEOCODER }) } }
            },
            action(getString(R.string.route_tiles), ValhallaRoutingProvider.hostOf(config.tiles).orEmpty()) {
                edit(R.string.route_tiles, config.tiles) { value -> change { it.copy(tiles = value.ifEmpty { RouteConfig.DEFAULT_TILES }) } }
            },
        ))
        card(listOf(SettingsUi.captionRow(this, getString(R.string.route_privacy_title), getString(R.string.route_privacy))))
    }

    private fun searchGroup(config: RouteConfig): List<View> {
        val caption = when (config.searchMode) {
            SearchMode.HYBRID -> if (config.googleList) R.string.search_mode_hybrid_list_caption else R.string.search_mode_hybrid_caption
            SearchMode.OSM -> R.string.search_mode_osm_caption
            SearchMode.GOOGLE -> R.string.search_mode_google_caption
        }
        return listOfNotNull(
            SettingsUi.segmentRow(this, getString(R.string.search_mode), listOf(
                SearchMode.HYBRID to getString(R.string.search_mode_hybrid),
                SearchMode.OSM to getString(R.string.search_mode_osm),
                SearchMode.GOOGLE to getString(R.string.search_mode_google)
            ), config.searchMode) { chosen -> change { it.copy(searchMode = chosen) } },
            SettingsUi.captionRow(this, getString(R.string.search_mode_about), getString(caption)),
            opens(Page.SEARCH, R.string.route_search_options_caption, R.drawable.ic_browser_search)
                .takeIf { searchOptions(config).isNotEmpty() }
        )
    }

    private fun searchOptions(config: RouteConfig): List<View> = listOfNotNull(
        toggle(R.string.route_suggest, R.string.route_suggest_caption, config.suggest) { it.copy(suggest = !it.suggest) }
            // With Google chosen nothing typed is sent anywhere until the search is asked for.
            .takeIf { config.searchMode != SearchMode.GOOGLE },
            toggle(R.string.search_google_list, R.string.search_google_list_warning, config.googleList) { it.copy(googleList = !it.googleList) }
                .takeIf { config.searchMode == SearchMode.HYBRID },
        SettingsUi.captionRow(this, getString(R.string.search_names), getString(when {
            OfflineNames.preparing.value -> R.string.search_names_preparing
            OfflineNames.ready -> R.string.search_names_ready
            else -> R.string.search_names_none
        })).takeIf { BuildConfig.OFFLINE_ROUTING },
        action(getString(R.string.search_google_key), getString(if (GoogleSearch.key(this).isEmpty()) R.string.route_not_set else R.string.search_google_key_set), ::editGoogleKey)
            .takeIf { BuildConfig.GOOGLE_PLACES && config.searchMode != SearchMode.OSM }
    )

    private fun driving(config: RouteConfig): List<View> = listOf(
        SettingsUi.segmentRow(this, getString(R.string.route_profile), listOf(
            RouteProfile.CAR to getString(R.string.route_profile_car),
            RouteProfile.MOTORCYCLE to getString(R.string.route_profile_motorcycle),
            RouteProfile.TRUCK to getString(R.string.route_profile_truck)
        ), config.profile) { chosen -> change { it.copy(profile = chosen) } },
        toggle(R.string.route_avoid_tolls, R.string.route_avoid_caption, config.avoidTolls) { it.copy(avoidTolls = !it.avoidTolls) },
        toggle(R.string.route_avoid_highways, R.string.route_avoid_caption, config.avoidHighways) { it.copy(avoidHighways = !it.avoidHighways) },
        toggle(R.string.route_auto_reroute, R.string.route_auto_reroute_caption, config.autoReroute) { it.copy(autoReroute = !it.autoReroute) },
        toggle(R.string.route_estimate, R.string.route_estimate_caption, config.deadReckoning) { it.copy(deadReckoning = !it.deadReckoning) },
        toggle(R.string.route_limits, R.string.route_limits_caption, config.speedLimits) { it.copy(speedLimits = !it.speedLimits) },
        toggle(R.string.route_energy, R.string.route_energy_caption, config.arrivalEnergy) {
            if (it.arrivalEnergy) TripEnergy.forget(this)
            it.copy(arrivalEnergy = !it.arrivalEnergy)
        },
    ) + listOfNotNull(FeatureGuard.run(FeatureGuard.Feature.ENERGY) { TripEnergy.ranges(this) }
        ?.let { SettingsUi.captionRow(this, getString(R.string.energy_range_title), it) })

    private fun voice(config: RouteConfig): List<View> = listOf(
        toggle(R.string.route_voice, R.string.route_voice_caption, config.voice) { it.copy(voice = !it.voice) },
    ) + if (!config.voice) emptyList() else listOf(
        SettingsUi.segmentRow(this, getString(R.string.route_voice_language), listOf(
            VoiceLanguage.AUTO to getString(R.string.route_voice_auto),
            VoiceLanguage.THAI to getString(R.string.route_voice_thai),
            VoiceLanguage.ENGLISH to getString(R.string.route_voice_english)
        ), config.voiceLanguage) { chosen -> change { it.copy(voiceLanguage = chosen) } },
        SettingsUi.segmentRow(this, getString(R.string.route_voice_volume),
            listOf(50, 75, 100).map { it to "$it%" }, config.voiceVolume) { chosen -> change { it.copy(voiceVolume = chosen) } },
    )

    private fun mapAndCar(config: RouteConfig): List<View> = listOf(
        SettingsUi.segmentRow(this, getString(R.string.route_marker), listOf(
            VehicleMarker.ARROW to getString(R.string.route_marker_arrow), VehicleMarker.SEDAN to getString(R.string.route_marker_sedan),
            VehicleMarker.SUV to getString(R.string.route_marker_suv), VehicleMarker.PICKUP to getString(R.string.route_marker_pickup),
            VehicleMarker.EV to getString(R.string.route_marker_ev)
        ), config.marker) { chosen -> change { it.copy(marker = chosen) } },
        SettingsUi.segmentRow(this, getString(R.string.route_driver_side), listOf(
            false to getString(R.string.route_driver_left), true to getString(R.string.route_driver_right)
        ), config.driverRight) { chosen -> change { it.copy(driverRight = chosen) } },
        toggle(R.string.route_hide_zoom, R.string.route_hide_zoom_caption, config.hideZoom) { it.copy(hideZoom = !it.hideZoom) },
        toggle(R.string.route_floating, R.string.route_floating_caption, config.floatingMap) { it.copy(floatingMap = !it.floatingMap) },
        toggle(R.string.route_floating_grows, R.string.route_floating_grows_caption, config.floatingGrows) { it.copy(floatingGrows = !it.floatingGrows) },
        toggle(R.string.route_map_home, R.string.route_map_home_caption, config.mapHome) { it.copy(mapHome = !it.mapHome) },
        toggle(R.string.route_dashboard_map, R.string.route_dashboard_map_caption, config.dashboardMap) { it.copy(dashboardMap = !it.dashboardMap) },
        toggle(R.string.route_duo_map, R.string.route_duo_map_caption, config.duoMap) { it.copy(duoMap = !it.duoMap) },
        toggle(R.string.route_heading_up, R.string.route_heading_up_caption, config.headingUp) { it.copy(headingUp = !it.headingUp) },
        toggle(R.string.route_perspective, R.string.route_perspective_caption, config.perspective) { it.copy(perspective = !it.perspective) },
        toggle(R.string.route_auto_zoom, R.string.route_auto_zoom_caption, config.autoZoom) { it.copy(autoZoom = !it.autoZoom) },
        toggle(R.string.route_save_recent, R.string.route_save_recent_caption, config.saveRecent) {
            if (it.saveRecent) SavedPlaces.clearRecent(this)
            it.copy(saveRecent = !it.saveRecent)
        },
        action(getString(R.string.route_clear_cache)) {
            org.maplibre.android.MapLibre.getInstance(applicationContext)
            org.maplibre.android.offline.OfflineManager.getInstance(applicationContext).clearAmbientCache(null)
            Toast.makeText(this, R.string.route_cache_cleared, Toast.LENGTH_SHORT).show()
        },
    )

    /** What was entered before is not shown again; saving nothing removes it. */
    private fun editGoogleKey() {
        val input = EditText(this).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.search_google_key)
            .setMessage(R.string.search_google_key_about)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (!GoogleSearch.setKey(this, input.text.toString().trim())) Toast.makeText(this, R.string.search_google_key_failed, Toast.LENGTH_LONG).show()
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun setEndpoint(value: String) {
        if (value.isNotEmpty() && ValhallaRoutingProvider.hostOf(value) == null) {
            Toast.makeText(this, R.string.route_endpoint_invalid, Toast.LENGTH_LONG).show()
            return
        }
        change { it.copy(endpoint = value) }
    }

    private fun edit(title: Int, current: String, save: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(current)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ -> save(input.text.toString().trim()) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
