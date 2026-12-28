package dev.autobridge.navigation.route

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.transition.TransitionManager
import android.util.Rational
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.autobridge.BuildConfig
import dev.autobridge.R
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.core.state.RuntimeContextStore
import dev.autobridge.diagnostics.FeatureGuard
import dev.autobridge.i18n.AppLocale
import dev.autobridge.navigation.Navigation
import dev.autobridge.navigation.offline.OfflineMapsActivity
import dev.autobridge.navigation.offline.OfflineStatus
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import dev.autobridge.ui.SystemBack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The phone's map-first navigation screen: the map fills it, with search on top and one sheet that
 * follows the session. The session, map and turn card are the ones the car uses.
 */
class NavigationMapActivity : Activity() {
    private var map: RouteMap? = null
    private val scope = MainScope()
    private var watch: Job? = null
    private val texts by lazy { NativeTexts(this) }

    private lateinit var top: LinearLayout
    private lateinit var search: EditText
    private lateinit var turn: TurnCard
    private lateinit var tools: LinearLayout
    private lateinit var sheet: LinearLayout
    private lateinit var sheetScroll: ScrollView
    private lateinit var attribution: TextView

    private var results: List<Destination>? = null
    private var searching = false
    private var picked: Destination? = null
    private var note: String? = null
    private var sheetKey = ""
    private var tripValues = emptyList<TextView>()
    private var compass: MapGlyph? = null
    private var menu: AlertDialog? = null
    private var statusLine: TextView? = null
    private var offlineLine: TextView? = null
    private lateinit var speed: TextView
    private lateinit var limit: SpeedSignView
    private lateinit var badges: LinearLayout
    private var energyLine: TextView? = null
    private var searchOpen = true
    /** The layout [build] was made for. */
    private var driverRight = false

    /** Undoes [SystemBack.register]. */
    private var releaseBack: () -> Unit = {}

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        super.onCreate(savedInstanceState)
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
        val routeMap = FeatureGuard.run(FeatureGuard.Feature.MAP) { RouteMap(this) }
        if (routeMap == null) {
            // The page without a map still searches, routes and guides, and offers to turn the map on again.
            Toast.makeText(this, R.string.route_map_failed_phone, Toast.LENGTH_LONG).show()
            startActivity(NativeNavigationActivity.intent(this))
            return finish()
        }
        map = routeMap
        routeMap.onLongPress = ::dropPin
        // Looking around wants the map, not the search box; it folds into a button until asked for.
        routeMap.onMoved = {
            if (searchOpen && !search.hasFocus() && search.text.isEmpty() && picked == null && results == null) {
                searchOpen = false
                render()
            }
        }
        build(routeMap)
        releaseBack = SystemBack.register(this) { goBack() }
    }

    private fun build(routeMap: RouteMap) {
        (routeMap.view.parent as? FrameLayout)?.removeView(routeMap.view)
        driverRight = RouteSettings.current().driverRight
        val side = if (driverRight) Gravity.END else Gravity.START
        val otherSide = if (driverRight) Gravity.START else Gravity.END
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val root = FrameLayout(this).apply { setBackgroundColor(AutoBridgeDesign.INK) }
        root.addView(routeMap.view, FrameLayout.LayoutParams(-1, -1))
        // In landscape the cards take a column at the start, and the map keeps the rest.
        val column = if (landscape) dp(360) else -1

        search = AutoBridgeDesign.searchField(this, getString(R.string.route_search_hint), "") {}.apply {
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEARCH) run(text.toString())
                id == EditorInfo.IME_ACTION_SEARCH
            }
            setOnFocusChangeListener { _, focused -> if (focused) render() }
        }
        turn = TurnCard(this)
        top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), 0)
            addView(search, LinearLayout.LayoutParams(-1, -2))
            // Only as wide as its words, clear of the buttons at the end.
            addView(turn, LinearLayout.LayoutParams(-2, -2, 0f).apply {
                gravity = side
                if (driverRight) marginStart = dp(68) else marginEnd = dp(68)
            })
        }
        root.addView(top, FrameLayout.LayoutParams(column, -2, Gravity.TOP or side))

        sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        sheetScroll = ScrollView(this).apply {
            background = AutoBridgeDesign.surface(this@NavigationMapActivity, AutoBridgeDesign.SURFACE, 24)
            addView(sheet)
        }
        val half = (resources.displayMetrics.heightPixels * if (landscape) 0.6f else 0.45f).toInt()
        // As tall as its rows, up to a share of the screen, then it scrolls.
        root.addView(object : FrameLayout(this) {
            override fun onMeasure(width: Int, height: Int) =
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(half, MeasureSpec.AT_MOST))
        }.apply { addView(sheetScroll, FrameLayout.LayoutParams(-1, -2)) },
            FrameLayout.LayoutParams(column, -2, Gravity.BOTTOM or side).apply { setMargins(dp(8), 0, dp(8), dp(8)) })

        tools = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = otherSide
        }
        root.addView(tools, FrameLayout.LayoutParams(-2, -2, otherSide or Gravity.TOP).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
        })
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place(landscape) }

        speed = TextView(this).apply {
            textSize = 13f
            typeface = dev.autobridge.ui.AppFonts.bold()
            setTextColor(AutoBridgeDesign.TEXT)
            gravity = Gravity.CENTER
            background = AutoBridgeDesign.surface(this@NavigationMapActivity, AutoBridgeDesign.SURFACE, 32)
            visibility = View.GONE
        }
        limit = SpeedSignView(this).apply { visibility = View.GONE }
        badges = LinearLayout(this).apply {
            addView(speed, LinearLayout.LayoutParams(dp(64), dp(64)))
            addView(limit, LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginStart = dp(8) })
        }
        root.addView(badges, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))

        attribution = TextView(this).apply {
            text = MapStyle.ATTRIBUTION
            textSize = 10f
            setTextColor(AutoBridgeDesign.TEXT_MUTED)
            setBackgroundColor(AutoBridgeDesign.SURFACE)
            setPadding(dp(4), 0, dp(4), 0)
        }
        root.addView(attribution, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            top.setPadding(bars.left + dp(12), bars.top + dp(8), bars.right + dp(12), 0)
            val holder = sheetScroll.parent as View
            (attribution.layoutParams as FrameLayout.LayoutParams).bottomMargin = maxOf(bars.bottom, keyboard) + dp(2)
            (holder.layoutParams as FrameLayout.LayoutParams).setMargins(bars.left + dp(8), 0, bars.right + dp(8), maxOf(bars.bottom, keyboard) + dp(20))
            holder.requestLayout()
            insets
        }
        setContentView(root)
        sheetKey = ""
        render()
    }

    /** "Turn right" without the road, which the card shows on its own line. */
    private fun verb(state: SessionState): String? =
        state.progress?.next?.takeIf { state.phase == SessionPhase.ACTIVE }?.let { texts.instruction(it.copy(street = null)) }

    /** Puts the tools under whatever is on top, and keeps the camera's subject clear of the cards. */
    private fun place(landscape: Boolean) {
        val params = tools.layoutParams as FrameLayout.LayoutParams
        // In landscape the cards are in their own column, so the tools can start at the top.
        // Level with the turn card; under the search box, which takes the whole width.
        val wanted = if (search.visibility == View.VISIBLE && !landscape) top.bottom + dp(8) else top.paddingTop
        if (params.topMargin != wanted) {
            params.topMargin = wanted
            tools.post { tools.requestLayout() }
        }
        val holder = sheetScroll.parent as View
        if (inPip()) return
        // Just above the bottom card; in landscape beside it, where the map is.
        val at = badges.layoutParams as FrameLayout.LayoutParams
        val above = if (landscape) (holder.layoutParams as FrameLayout.LayoutParams).bottomMargin
        else (holder.parent as View).height - holder.top + dp(8)
        val start = when {
            !landscape -> top.paddingLeft
            driverRight -> (holder.left - dp(8) - badges.width).coerceAtLeast(0)
            else -> holder.right + dp(8)
        }
        if (at.bottomMargin != above || at.marginStart != start) {
            at.bottomMargin = above
            at.marginStart = start
            badges.post { badges.layoutParams = at }
        }
        map?.insetRight = if (driverRight) 0 else dp(72)
        map?.toolsLeft = if (driverRight) dp(72) else 0
        if (landscape && driverRight) map?.setInsets(0, 0, right = (holder.parent as View).width - holder.left)
        else if (landscape) map?.setInsets(holder.right, 0)
        else map?.setInsets(0, top.bottom, (holder.parent as View).height - holder.top)
    }

    override fun onStart() {
        super.onStart()
        val routeMap = map ?: return
        LocationFeed.acquire(this)
        routeMap.applyStyle(HomeDashboardLook.current().palette)
        watch = scope.launch {
            launch {
                combine(NativeNavigation.session.state, LocationFeed.fix, Navigation.state, RouteSettings.config) { _, _, _, _ -> }
                    .collect { render() }
            }
            launch {
                while (true) {
                    delay(2_000L)
                    NativeNavigation.session.tick()
                    render()
                }
            }
        }
        if (!LocationFeed.permitted(this)) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        LocationFeed.retry(this)
        render()
    }

    override fun onStop() {
        watch?.cancel()
        if (map != null) LocationFeed.release(this)
        super.onStop()
    }

    override fun onDestroy() {
        releaseBack()
        pip.value = false
        scope.cancel()
        map?.destroy()
        map = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val routeMap = map ?: return
        if (!inPip()) build(routeMap)
    }

    // ----- Android picture-in-picture -----

    private fun pipAvailable() = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    private fun inPip() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode

    private fun enterPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !pipAvailable()) return
        runCatching {
            enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(1, 1)).build())
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        menu?.dismiss()
        // Leaving during a trip keeps the map in sight; leaving while looking around does not.
        if (NativeNavigation.session.state.value.phase == SessionPhase.ACTIVE) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pip.value = isInPictureInPictureMode
        if (isInPictureInPictureMode) showSmall() else {
            map?.compact = false
            map?.let(::build)
        }
    }

    private var strip: TurnCard? = null

    private fun showSmall() {
        val routeMap = map ?: return
        menu?.dismiss()
        top.visibility = View.GONE
        tools.visibility = View.GONE
        (sheetScroll.parent as View).visibility = View.GONE
        badges.visibility = View.GONE
        attribution.textSize = 5f
        (attribution.layoutParams as FrameLayout.LayoutParams).bottomMargin = 0
        val small = TurnCard(this, small = true)
        strip = small
        (top.parent as FrameLayout).addView(small, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        small.bind(null, texts)
        routeMap.compact = true
        routeMap.insetRight = 0
        routeMap.toolsLeft = 0
        routeMap.setInsets(0, dp(34))
        routeMap.recenter()
    }

    // ----- Rendering -----

    private fun render() {
        val routeMap = map ?: return
        val state = NativeNavigation.session.state.value
        val fix = LocationFeed.fix.value
        routeMap.pin = picked?.point
        routeMap.render(state, fix)
        if (inPip()) {
            // A trip stopped from elsewhere leaves nothing for the small window to show.
            if (state.phase == SessionPhase.IDLE) return finish()
            strip?.visibility = if (Navigation.state.value.showsTrip) View.VISIBLE else View.GONE
            strip?.bind(null, texts)
            return
        }
        if (driverRight != RouteSettings.current().driverRight) return build(routeMap)
        val active = state.phase == SessionPhase.ACTIVE || state.phase == SessionPhase.ARRIVED
        search.visibility = if (state.phase == SessionPhase.IDLE && searchOpen) View.VISIBLE else View.GONE
        turn.visibility = if (active && Navigation.state.value.showsTrip) View.VISIBLE else View.GONE
        turn.invalidate()

        val key = "$searchOpen:${state.phase}:${state.selected}:${state.routes.size}:${state.error}:${results?.hashCode()}:$searching:" +
            // The whole place, not its point: a dropped pin gets its address after it is shown.
            "$picked:${fix != null}:$note:${search.hasFocus()}:${NativeNavigation.interrupted.value != null}:${RouteSettings.current()}"
        if (key != sheetKey) {
            sheetKey = key
            TransitionManager.beginDelayedTransition(sheetScroll.parent.parent as FrameLayout)
            fillSheet(state)
            fillTools(state)
        }
        statusLine?.let { line ->
            // The preview's own line says what the route buttons already do.
            val status = RouteStatus.line(this, texts, state, fix).takeIf { state.phase != SessionPhase.PREVIEW }
            line.text = status
            line.visibility = if (status == null) View.GONE else View.VISIBLE
        }
        offlineLine?.text = OfflineStatus.here(this, fix?.point)
        // Until a fix good enough to follow arrives, the whole route's figures stand in.
        val seconds = state.progress?.remainingSec ?: state.route?.durationSec
        val meters = state.progress?.remainingM ?: state.route?.distanceM
        if (seconds != null && meters != null) {
            tripValues.zip(listOf(texts.duration(seconds), texts.distance(meters), texts.arrivalTime(seconds)))
                .forEach { (view, value) -> view.text = value }
        }
        if (turn.visibility == View.VISIBLE) {
            val then = state.progress?.then?.let { getString(R.string.route_then, texts.instruction(it)) }
            turn.bind(verb(state), texts, then)
        }
        val speedMps = fix?.speedMps?.takeIf { state.phase == SessionPhase.ACTIVE }
        speed.visibility = if (speedMps == null) View.GONE else View.VISIBLE
        speedMps?.let { speed.text = getString(R.string.route_speed_kmh, (it * 3.6f).toInt()).replaceFirst(" ", "\n") }
        limit.bind(state.speedLimit, (speedMps ?: 0f) * 3.6f)
        energyLine?.let { line ->
            val words = FeatureGuard.run(FeatureGuard.Feature.ENERGY) { TripEnergy.line(this, state) }
            line.text = words
            line.visibility = if (words == null) View.GONE else View.VISIBLE
        }
        compass?.bearing = routeMap.bearing
    }

    /** Time left, distance left and arrival, side by side, with End at the far edge. */
    private fun tripBar() {
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        tripValues = List(3) { index ->
            if (index > 0) bar.addView(View(this).apply { setBackgroundColor(AutoBridgeDesign.HAIRLINE) },
                LinearLayout.LayoutParams(dp(1), dp(20)))
            TextView(this).apply {
                textSize = 17f
                typeface = dev.autobridge.ui.AppFonts.bold()
                setTextColor(AutoBridgeDesign.TEXT)
                gravity = Gravity.CENTER
                maxLines = 1
                setAutoSizeTextTypeUniformWithConfiguration(11, 17, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                bar.addView(this, LinearLayout.LayoutParams(0, dp(48), 1f))
            }
        }
        bar.addView(AutoBridgeDesign.pill(this, getString(R.string.route_end), primary = true) { NativeNavigation.stop() }
            .apply { minimumHeight = dp(48); minimumWidth = dp(80) })
        sheet.addView(bar)
        energyLine = line("", muted = true)
        sheet.addView(energyLine)
    }

    private fun fillSheet(state: SessionState) {
        sheet.removeAllViews()
        tripValues = emptyList()
        offlineLine = null
        energyLine = null
        statusLine = line("", muted = true)
        sheet.addView(statusLine)
        state.error?.let { sheet.addView(line(RouteStatus.error(this, it))) }
        note?.let { sheet.addView(line(it)) }
        when (state.phase) {
            SessionPhase.IDLE -> idle()
            SessionPhase.ROUTING -> {
                sheet.addView(line(state.destination?.label.orEmpty(), title = true))
                button(R.string.route_cancel) { NativeNavigation.stop() }
            }
            SessionPhase.PREVIEW -> {
                sheet.addView(line(short(state.destination?.label.orEmpty()), title = true))
                state.routes.singleOrNull()?.let { sheet.addView(line(summary(it))) }
                state.route?.let { OfflineStatus.source(this, it) }?.let { sheet.addView(line(it, muted = true)) }
                add(LinearLayout(this).apply {
                    addView(AutoBridgeDesign.pill(context, getString(R.string.route_start), primary = true) {
                        NativeNavigation.start()
                        map?.recenter()
                    }.apply { minimumHeight = dp(48) }, LinearLayout.LayoutParams(0, -2, 2f).apply { marginEnd = dp(8) })
                    addView(AutoBridgeDesign.pill(context, getString(R.string.route_cancel)) { NativeNavigation.stop() }
                        .apply { minimumHeight = dp(48) }, LinearLayout.LayoutParams(0, -2, 1f))
                })
                // Start is the one filled button here; the chosen route is ticked.
                if (state.routes.size > 1) state.routes.forEachIndexed { index, route ->
                    val tick = if (index == state.selected) "\u2713  " else ""
                    add(AutoBridgeDesign.pill(this, tick + summary(route)) { NativeNavigation.session.select(index) }
                        .apply { isSelected = index == state.selected })
                }
            }
            SessionPhase.ACTIVE, SessionPhase.ARRIVED -> {
                tripBar()
            }
        }
    }

    private fun summary(route: Route) = "${texts.duration(route.durationSec)} · ${texts.distance(route.distanceM)}" +
        if (route.hasToll) " · ${getString(R.string.route_has_toll)}" else ""

    private fun idle() {
        val chosen = picked
        val found = results
        val routing = RouteSettings.current().routingEnabled
        when {
            !routing -> sheet.addView(line(getString(R.string.route_enable_routing_caption), muted = true))
            chosen != null -> placeCard(chosen)
            searching -> sheet.addView(line(getString(R.string.route_searching), muted = true))
            found != null -> {
                if (found.isEmpty()) sheet.addView(line(getString(R.string.route_no_results), muted = true))
                found.forEach { place(it) }
            }
            else -> {
                if (BuildConfig.OFFLINE_ROUTING) {
                    offlineLine = AutoBridgeDesign.pill(this, "") { startActivity(OfflineMapsActivity.intent(this)) }
                        .apply { minimumHeight = dp(40) } as TextView
                    add(offlineLine!!)
                }
                NativeNavigation.interrupted.value?.let { trip ->
                    add(AutoBridgeDesign.pill(this, "${getString(R.string.route_resume)} · ${trip.destination.label.substringBefore(", ")}", primary = true) {
                        scope.launch {
                            if (!NativeNavigation.resume()) note = getString(R.string.route_no_position)
                            render()
                        }
                    })
                }
                // Saved places stand in for suggestions: the public search server forbids search-as-you-type.
                val saved = listOfNotNull(SavedPlaces.home(this), SavedPlaces.work(this)) +
                    SavedPlaces.favorites(this) + SavedPlaces.recent(this)
                if (saved.isEmpty()) sheet.addView(line(getString(R.string.route_pick_hint), muted = true))
                sheet.addView(categories())
                saved.distinct().take(8).forEach { place(it) }
            }
        }
    }

    /** Name, how far and where; then one large way to go, and the lesser choices side by side. */
    private fun placeCard(place: Destination) {
        val parts = place.label.split(", ")
        sheet.addView(line(parts.first(), title = true).apply {
            textSize = 20f
            typeface = dev.autobridge.ui.AppFonts.bold()
        })
        LocationFeed.fix.value?.point?.let {
            sheet.addView(line(texts.distance(Geo.distance(it, place.point))).apply { setTextColor(AutoBridgeDesign.ACCENT) })
        }
        parts.drop(1).joinToString(", ").takeIf { it.isNotBlank() }?.let { sheet.addView(line(it, muted = true)) }
        add(AutoBridgeDesign.pill(this, getString(R.string.route_go), primary = true) { go(place) }
            .apply { minimumHeight = dp(56) })
        // With the car connected its map shows whatever is planned here; before that, the place can wait for it.
        if (!RuntimeContextStore.context.value.connected) button(R.string.route_send_to_car) {
            scope.launch {
                NativeNavigation.sendToCar(place, connected = false)
                Toast.makeText(this@NavigationMapActivity, R.string.route_send_waiting, Toast.LENGTH_LONG).show()
                picked = null
                render()
            }
        }
        add(LinearLayout(this).apply {
            addView(AutoBridgeDesign.pill(context, getString(R.string.route_save_favorite)) {
                SavedPlaces.addFavorite(context, place)
                Toast.makeText(context, R.string.route_saved_places, Toast.LENGTH_SHORT).show()
            }.apply { minimumHeight = dp(48) }, LinearLayout.LayoutParams(0, -2, 2f).apply { marginEnd = dp(8) })
            addView(AutoBridgeDesign.pill(context, getString(R.string.route_cancel)) {
                picked = null
                render()
            }.apply { minimumHeight = dp(48) }, LinearLayout.LayoutParams(0, -2, 1f))
        })
    }

    /** One press, one search of that kind round here; nothing is sent while typing. */
    private fun categories() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        // Three to a row, so no label is cut at the edge.
        listOf(
            "fuel" to R.string.route_near_fuel, "parking" to R.string.route_near_parking,
            "cafe" to R.string.route_near_cafe, "restaurant" to R.string.route_near_food,
            "charging_station" to R.string.route_near_charging
        ).chunked(3).forEach { row ->
            addView(LinearLayout(context).apply {
                row.forEach { (kind, label) ->
                    addView(AutoBridgeDesign.pill(context, getString(label)) { near(kind) }.apply { minimumHeight = dp(48) },
                        LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6); topMargin = dp(6) })
                }
            })
        }
    }

    private fun near(kind: String) {
        val here = LocationFeed.fix.value?.point
        if (here == null) {
            note = getString(R.string.route_no_position)
            render()
            return
        }
        look { NativeNavigation.search().nearby(kind, here) }
    }

    /** The server's label is the whole address; its first parts name the place. */
    private fun short(label: String) = label.split(", ").take(3).joinToString(", ")

    private fun place(place: Destination) {
        val away = LocationFeed.fix.value?.point?.let { texts.distance(Geo.distance(it, place.point)) }
        val name = short(place.label)
        // Name first and large, where it is under it, how far at the end: scanned, not read.
        val parts = name.split(", ", limit = 2)
        add(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = AutoBridgeDesign.tappable(context, AutoBridgeDesign.SURFACE_RAISED, 16)
            isFocusable = true
            setOnClickListener { pick(place) }
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(line(parts[0], title = true).oneLine())
                parts.getOrNull(1)?.let { addView(line(it, muted = true).oneLine()) }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            away?.let {
                addView(line(it).apply { setTextColor(AutoBridgeDesign.ACCENT) },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
            }
        })
    }

    private fun TextView.oneLine() = apply {
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun fillTools(state: SessionState) {
        tools.removeAllViews()
        compass = null
        // Smaller in landscape, so the whole column fits the shorter screen.
        val short = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val side = dp(if (short) 44 else 52)
        fun round(button: View, label: Int, onClick: () -> Unit) {
            button.contentDescription = getString(label)
            button.background = AutoBridgeDesign.tappable(this, AutoBridgeDesign.SURFACE, 26)
            button.setOnClickListener { onClick() }
            tools.addView(button, LinearLayout.LayoutParams(side, side).apply { bottomMargin = dp(if (short) 6 else 10) })
        }
        if (!searchOpen && state.phase == SessionPhase.IDLE) round(MapGlyph(this, MapGlyph.Kind.SEARCH), R.string.route_search) {
            searchOpen = true
            render()
            search.requestFocus()
            getSystemService(InputMethodManager::class.java).showSoftInput(search, 0)
        }
        round(MapGlyph(this, MapGlyph.Kind.LOCATE), R.string.route_recenter) { map?.recenter() }
        val needle = MapGlyph(this, MapGlyph.Kind.COMPASS)
        round(needle, R.string.route_heading_up) {
            RouteSettings.update(this) { it.copy(headingUp = !it.headingUp) }
            map?.recenter()
        }
        compass = needle
        val tilted = RouteSettings.current().perspective
        round(TextView(this).apply {
            text = if (tilted) "3D" else "2D"
            textSize = 15f
            typeface = dev.autobridge.ui.AppFonts.bold()
            setTextColor(AutoBridgeDesign.TEXT)
            gravity = Gravity.CENTER
        }, R.string.route_perspective) { toggle { it.copy(perspective = !it.perspective) } }
        if (state.route != null) round(MapGlyph(this, MapGlyph.Kind.OVERVIEW), R.string.route_overview) { map?.overview() }
        if (state.phase == SessionPhase.ACTIVE && pipAvailable()) {
            round(MapGlyph(this, MapGlyph.Kind.PIP), R.string.route_pip) { enterPip() }
        }
        round(MapGlyph(this, MapGlyph.Kind.LAYERS), R.string.route_layers) { layers() }
    }

    private fun layers() {
        val config = RouteSettings.current()
        val state = NativeNavigation.session.state.value
        fun checked(on: Boolean, label: Int) = (if (on) "\u2713  " else "\u2003 ") + getString(label)
        val rows = mutableListOf<Pair<String, () -> Unit>>(
            checked(config.perspective, R.string.route_perspective) to { toggle { it.copy(perspective = !it.perspective) } },
            checked(config.headingUp, R.string.route_heading_up) to { toggle { it.copy(headingUp = !it.headingUp) } },
            checked(config.floatingMap, R.string.route_floating) to { toggle { it.copy(floatingMap = !it.floatingMap) } },
        )
        if (state.route != null) rows += getString(R.string.route_overview) to { map?.overview(); Unit }
        if (state.phase == SessionPhase.ACTIVE && pipAvailable()) rows += getString(R.string.route_pip) to { enterPip() }
        rows += getString(R.string.route_settings) to { startActivity(NativeNavigationActivity.intent(this)) }
        menu = AlertDialog.Builder(this)
            .setTitle(R.string.route_layers)
            .setItems(rows.map { it.first }.toTypedArray()) { _, which -> rows[which].second() }
            .show()
    }

    private fun toggle(change: (RouteConfig) -> RouteConfig) {
        RouteSettings.update(this, change)
        map?.applyStyle(HomeDashboardLook.current().palette)
        map?.recenter()
    }

    // ----- Actions -----

    private fun run(query: String) {
        if (query.isBlank()) return
        look { NativeNavigation.search().search(query, LocationFeed.fix.value?.point) }
    }

    private fun look(find: suspend () -> List<Destination>) {
        picked = null
        note = null
        searching = true
        hideKeyboard()
        render()
        scope.launch {
            try {
                results = find()
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutingException) {
                results = null
                note = RouteStatus.searchError(this@NavigationMapActivity, error.error)
            } finally {
                searching = false
            }
            render()
        }
    }

    private fun pick(place: Destination) {
        if (NativeNavigation.session.state.value.phase != SessionPhase.IDLE) return
        picked = place
        note = null
        hideKeyboard()
        map?.show(place.point)
        render()
    }

    /** A pin first, its address when the server answers. */
    private fun dropPin(point: GeoPoint) {
        if (NativeNavigation.session.state.value.phase != SessionPhase.IDLE) return
        val label = "%s, %.5f, %.5f".format(java.util.Locale.US, getString(R.string.route_dropped_pin), point.lat, point.lon)
        pick(Destination(point, label))
        scope.launch {
            val named = runCatching { NativeNavigation.search().reverse(point) }.getOrNull() ?: return@launch
            if (picked?.point == point) {
                picked = named
                render()
            }
        }
    }

    private fun go(place: Destination) {
        note = null
        scope.launch {
            if (NativeNavigation.plan(place)) {
                picked = null
                results = null
            } else note = getString(R.string.route_no_position)
            render()
        }
    }

    private fun hideKeyboard() {
        search.clearFocus()
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(search.windowToken, 0)
    }

    /** Back closes the picked place, then the search results, and only then the screen. */
    private fun goBack() {
        if (picked == null && results == null) return SystemBack.finishFromBack(this)
        if (picked != null) picked = null else results = null
        render()
    }

    // Older devices only; the rest come through [SystemBack]. See its table.
    @Deprecated("Back is handled by SystemBack where the platform no longer calls this", ReplaceWith("goBack()"))
    @Suppress("DEPRECATION")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() = goBack()

    private fun add(view: View) = sheet.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

    private fun button(label: Int, primary: Boolean = false, onClick: () -> Unit) =
        add(AutoBridgeDesign.pill(this, getString(label), primary = primary, onClick = onClick).apply { minimumHeight = dp(48) })

    private fun line(value: String, title: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        text = value
        textSize = if (title) 17f else 14f
        setTextColor(if (muted) AutoBridgeDesign.TEXT_MUTED else AutoBridgeDesign.TEXT)
    }

    companion object {
        /** True while the map is in Android's floating window, so no second one is drawn over a page. */
        val pip = kotlinx.coroutines.flow.MutableStateFlow(false)

        fun intent(context: Context): Intent = Intent(context, NavigationMapActivity::class.java)
    }
}
