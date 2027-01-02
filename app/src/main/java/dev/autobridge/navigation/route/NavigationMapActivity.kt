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
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import dev.autobridge.navigation.offline.OfflineNames
import dev.autobridge.navigation.offline.OfflineStatus
import dev.autobridge.navigation.provider.NavigationProviders
import dev.autobridge.navigation.search.FoundPlaces
import dev.autobridge.navigation.search.GoogleSearch
import dev.autobridge.navigation.search.OpeningHours
import dev.autobridge.navigation.search.PlaceDetails
import dev.autobridge.navigation.search.PlaceText
import dev.autobridge.navigation.search.SearchMode
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import dev.autobridge.ui.BottomSheet
import dev.autobridge.ui.SystemBack
import java.util.Calendar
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
    private lateinit var searchBar: LinearLayout
    /** The search box and the settings button beside it. */
    private lateinit var searchRow: LinearLayout
    /** The end of the search box: clears it, or with nothing to clear, starts writing in it. */
    private lateinit var clear: android.widget.ImageButton
    private lateinit var offers: LinearLayout
    private lateinit var offersCard: ScrollView
    private var keyboard = 0

    /** The search box is being written in, and the list under it stands in for the cards and buttons. */
    private var typing = false
    private var asking: Job? = null
    private lateinit var kinds: View
    private lateinit var turn: TurnCard
    private lateinit var tools: LinearLayout
    private lateinit var sheet: LinearLayout
    private lateinit var sheetScroll: ScrollView
    /** Stays at the foot of the bottom card while the rows above scroll. */
    private lateinit var footer: LinearLayout
    private lateinit var attribution: TextView

    private var results: List<Destination>? = null
    private var resultsTitle = ""

    /** The results came from the downloaded map alone. */
    private var resultsOffline = false

    /** The words Google was, or could be, asked for. */
    private var askedGoogle = ""
    private var toFrame: List<GeoPoint>? = null
    private val frame = Runnable {
        toFrame?.let { map?.showAll(it) }
        toFrame = null
    }
    private var searching = false
    private var picked: Destination? = null

    /** The servers' names for the places shown, to ask for the details of the one that is opened. */
    private val identities = HashMap<GeoPoint, String>()
    private var details: Pair<GeoPoint, PlaceDetails>? = null
    private var detailing: Job? = null
    private var note: String? = null
    private var sheetKey = ""
    private var tripValues = emptyList<TextView>()
    private var compass: MapGlyph? = null
    private var menu: AlertDialog? = null
    private var options: BottomSheet? = null
    private var statusLine: TextView? = null
    private var offlineLine: TextView? = null
    private lateinit var speed: TextView
    private lateinit var limit: View
    private lateinit var speedRow: LinearLayout
    private var energyLine: TextView? = null

    /** Off once the map has been moved by hand: looking around wants the map, not the search box. */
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
        val routeMap = FeatureGuard.run(FeatureGuard.Feature.MAP) { RouteMap(this, texture = false) }
        if (routeMap == null) {
            // The page without a map still searches, routes and guides, and offers to turn the map on again.
            Toast.makeText(this, R.string.route_map_failed_phone, Toast.LENGTH_LONG).show()
            startActivity(NativeNavigationActivity.intent(this))
            return finish()
        }
        map = routeMap
        routeMap.onLongPress = ::dropPin
        routeMap.onPlace = ::openPlace
        routeMap.onResult = { index -> results?.getOrNull(index)?.let(::pick) }
        // The button that brings the vehicle back appears at once, not at the next position.
        routeMap.onLookAway = { search.post(::render) }
        // The search box folds into a button until asked for.
        routeMap.onMoved = {
            if (searchOpen && !typing && search.text.isEmpty() && picked == null && results == null) {
                searchOpen = false
                render()
            }
        }
        build(routeMap)
        releaseBack = SystemBack.register(this) { goBack() }
        if (savedInstanceState == null) showAsked(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        showAsked(intent)
    }

    /** A place shared from another app, see [SharedPlaceOpener]. */
    private fun showAsked(intent: Intent?) {
        val text = intent?.getStringExtra(EXTRA_SHARED) ?: return
        // Read once: the same intent comes back when the screen is made again.
        intent.removeExtra(EXTRA_SHARED)
        if (map == null) return
        searching = true
        render()
        scope.launch {
            val found = SharedPlace.read(text)
            searching = false
            val place = found?.place
            when {
                place != null -> {
                    pick(place)
                    // On the way it is offered as a stop, and the map stays with the vehicle.
                    if (NativeNavigation.session.state.value.phase == SessionPhase.ACTIVE) picked = place
                    else SharedPlaceOpener.keepForCar(this@NavigationMapActivity, place)
                }
                found != null && found.onlyForMaps -> SharedPlaceOpener.offerMaps(this@NavigationMapActivity, found.query)
                found != null -> run(found.query, shared = true)
                else -> note = getString(R.string.route_no_results)
            }
            render()
        }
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

        search = AutoBridgeDesign.searchField(this, getString(R.string.route_search_places), "") {
            if (::clear.isInitialized) {
                showClear()
                if (typing) {
                    offer(it)
                    render()
                }
            }
        }.apply {
            background = null
            setPadding(0, dp(14), 0, dp(14))
            textSize = 16f
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEARCH) run(text.toString())
                id == EditorInfo.IME_ACTION_SEARCH
            }
            setOnFocusChangeListener { _, focused ->
                if (focused && NativeNavigation.session.state.value.phase == SessionPhase.IDLE) {
                    typing = true
                    offer(text.toString())
                }
                render()
            }
        }
        clear = icon(R.drawable.ic_browser_close, R.string.route_clear_search) {
            if (clearable()) {
                picked = null
                results = null
                note = null
                search.setText("")
            }
            // Cleared to type something else, so the letters are ready.
            search.requestFocus()
            getSystemService(InputMethodManager::class.java).showSoftInput(search, 0)
            render()
        }
        searchBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = AutoBridgeDesign.surface(context, AutoBridgeDesign.SURFACE, 28)
            elevation = dp(3).toFloat()
            addView(icon(R.drawable.ic_browser_back, R.string.browser_back) { goBack() }, LinearLayout.LayoutParams(dp(48), dp(52)))
            addView(search, LinearLayout.LayoutParams(0, -2, 1f))
            addView(clear, LinearLayout.LayoutParams(dp(48), dp(52)))
        }
        val gear = icon(R.drawable.ic_browser_settings, R.string.route_settings) { startActivity(NativeNavigationActivity.intent(this)) }.apply {
            background = AutoBridgeDesign.tappable(context, AutoBridgeDesign.SURFACE, 26)
            elevation = dp(3).toFloat()
        }
        searchRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(searchBar, LinearLayout.LayoutParams(0, -2, 1f))
            addView(gear, LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginStart = dp(8) })
        }
        offers = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(8))
        }
        // Under the words being typed, as far down as the keyboard leaves room.
        offersCard = object : ScrollView(this) {
            override fun onMeasure(width: Int, height: Int) =
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(room(), MeasureSpec.AT_MOST))

            private fun room(): Int {
                val bar = this@NavigationMapActivity.top
                val all = (bar.parent as? View)?.height?.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
                return (all - keyboard - bar.paddingTop - searchRow.measuredHeight -
                    (if (kinds.visibility == VISIBLE) kinds.measuredHeight + dp(8) else 0) - dp(36)).coerceAtLeast(dp(120))
            }
        }.apply {
            background = AutoBridgeDesign.surface(this@NavigationMapActivity, AutoBridgeDesign.SURFACE, 24)
            elevation = dp(3).toFloat()
            clipToOutline = true
            isFocusable = false
            addView(offers)
        }
        kinds = categories()
        turn = TurnCard(this)
        top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), 0)
            addView(searchRow, LinearLayout.LayoutParams(-1, -2))
            addView(kinds, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(offersCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(turn, LinearLayout.LayoutParams(-2, -2).apply { gravity = side })
        }
        root.addView(top, FrameLayout.LayoutParams(column, -2, Gravity.TOP or side))

        sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        sheetScroll = ScrollView(this).apply { addView(sheet) }
        footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }
        val screen = resources.displayMetrics.heightPixels
        // As tall as its rows, up to a share of the screen, then the rows scroll over the footer.
        val holder = object : LinearLayout(this) {
            override fun onMeasure(width: Int, height: Int) {
                // Choosing a route wants the routes and the button in sight more than the map.
                val choosing = NativeNavigation.session.state.value.phase == SessionPhase.PREVIEW
                val share = if (landscape || choosing) 0.6f else 0.45f
                super.onMeasure(width, MeasureSpec.makeMeasureSpec((screen * share).toInt(), MeasureSpec.AT_MOST))
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = AutoBridgeDesign.surface(this@NavigationMapActivity, AutoBridgeDesign.SURFACE, 24)
            clipToOutline = true
            addView(sheetScroll, LinearLayout.LayoutParams(-1, -2, 1f))
            addView(footer, LinearLayout.LayoutParams(-1, -2))
        }
        root.addView(holder,
            FrameLayout.LayoutParams(column, -2, Gravity.BOTTOM or side).apply { setMargins(dp(8), 0, dp(8), dp(8)) })
        tools = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = otherSide
        }
        root.addView(tools, FrameLayout.LayoutParams(-2, -2, otherSide or Gravity.BOTTOM).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
        })
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place(landscape) }
        (sheetScroll.parent as View).addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place(landscape) }

        speed = TextView(this).apply {
            textSize = 13f
            typeface = dev.autobridge.ui.AppFonts.bold()
            setTextColor(AutoBridgeDesign.TEXT)
            gravity = Gravity.CENTER
            background = AutoBridgeDesign.surface(this@NavigationMapActivity, AutoBridgeDesign.SURFACE, 32)
        }
        limit = object : View(this) {
            private val renderer = dev.autobridge.navigation.NavWidgetRenderer(context)
            override fun onDraw(canvas: android.graphics.Canvas) {
                val kmh = Navigation.state.value.info?.speedLimitKmh ?: return
                renderer.drawLimit(canvas, width / 2f, height / 2f, width / 2f - 1, "$kmh",
                    dev.autobridge.navigation.NavigationWidget.theme(HomeDashboardLook.current()))
            }
        }
        speedRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            addView(speed, LinearLayout.LayoutParams(dp(64), dp(64)))
            addView(limit, LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginStart = dp(6) })
        }
        root.addView(speedRow, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))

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
            keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            offersCard.requestLayout()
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
        state.progress?.next?.takeIf { state.phase == SessionPhase.ACTIVE }?.let { texts.instruction(it.copy(street = null, exitSign = null)) }

    /** Puts the buttons above the bottom card, by the thumb, and keeps the camera's subject clear of the cards. */
    private fun place(landscape: Boolean) {
        val holder = sheetScroll.parent as View
        if (inPip()) return
        // Just above the bottom card; in landscape beside it, where the map is.
        val height = (holder.parent as View).height
        val low = (holder.layoutParams as FrameLayout.LayoutParams).bottomMargin
        val above = if (landscape || holder.height == 0) low else height - holder.top + dp(8)
        // Moved, not laid out again: this runs inside a layout pass.
        tools.translationY = -above.toFloat()
        speedRow.translationY = -above.toFloat()
        // On the side the buttons leave free.
        val wide = (holder.parent as View).width
        speedRow.translationX = when {
            driverRight -> ((if (landscape) holder.left - dp(8) else wide - top.paddingRight) - speedRow.width).coerceAtLeast(0)
            landscape -> holder.right + dp(8)
            else -> top.paddingLeft
        }.toFloat()
        map?.insetRight = if (driverRight) 0 else dp(72)
        map?.toolsLeft = if (driverRight) dp(72) else 0
        if (landscape && driverRight) map?.setInsets(0, 0, right = wide - holder.left)
        else if (landscape) map?.setInsets(holder.right, 0)
        else map?.setInsets(0, top.bottom, height - holder.top)
        // Framed once the card and the keyboard have come to rest, so no pin ends up under either.
        if (toFrame != null) {
            holder.removeCallbacks(frame)
            holder.postDelayed(frame, SETTLE_MS)
        }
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
            val wanted = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            // The trip's notification; the settings page is no longer passed on the way here.
            if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
            requestPermissions(wanted.toTypedArray(), 1)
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
        options?.dismiss()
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
        options?.dismiss()
        top.visibility = View.GONE
        tools.visibility = View.GONE
        (sheetScroll.parent as View).visibility = View.GONE
        speedRow.visibility = View.GONE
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
        val idle = state.phase == SessionPhase.IDLE
        searchRow.visibility = if (idle) View.VISIBLE else View.GONE
        // Only the box folds away; the gear beside it stays.
        searchBar.visibility = if (searchOpen) View.VISIBLE else View.INVISIBLE
        if (!idle) typing = false
        // Nothing typed yet: a kind of place is the quicker way to start.
        val start = if (typing) search.text.isBlank() else picked == null && results == null && !searching
        kinds.visibility = if (idle && start && searchOpen && RouteSettings.current().routingEnabled) View.VISIBLE else View.GONE
        offersCard.visibility = if (typing) View.VISIBLE else View.GONE
        (sheetScroll.parent as View).visibility = if (typing) View.INVISIBLE else View.VISIBLE
        tools.visibility = if (typing) View.INVISIBLE else View.VISIBLE
        showClear()
        routeMap.results = if (idle && picked == null) results.orEmpty().map { it.point } else emptyList()
        turn.visibility = if (active && Navigation.state.value.showsTrip) View.VISIBLE else View.GONE
        turn.invalidate()

        val key = "$searchOpen:${state.phase}:${state.selected}:${state.routes.size}:${state.error}:${results?.hashCode()}:$searching:" +
            // The whole place, not its point: a dropped pin gets its address after it is shown.
            "$picked:$details:${fix != null}:${routeMap.following}:${turned(routeMap)}:$note:${NativeNavigation.interrupted.value != null}:${RouteSettings.current()}"
        if (key != sheetKey) {
            sheetKey = key
            // Not animated: a layout asked for during a transition is dropped, which left the card where the keyboard was.
            fillSheet(state)
            fillTools(state)
        }
        statusLine?.let { line ->
            // The preview's own line says what the route buttons already do.
            val status = RouteStatus.line(this, texts, state, fix)
                .takeIf { state.phase != SessionPhase.PREVIEW && !(idle && (picked != null || results != null)) }
            line.text = status
            line.visibility = if (status == null) View.GONE else View.VISIBLE
        }
        offlineLine?.let { line ->
            line.text = "${getString(R.string.offline_title)} · ${OfflineStatus.here(this, fix?.point)}"
        }
        // Until a fix good enough to follow arrives, the whole route's figures stand in.
        val seconds = state.progress?.remainingSec ?: state.route?.durationSec
        val meters = state.progress?.remainingM ?: state.route?.distanceM
        if (seconds != null && meters != null) {
            tripValues.zip(listOf(texts.duration(seconds), texts.distance(meters), texts.arrivalTime(seconds)))
                .forEach { (view, value) -> view.text = value }
        }
        if (turn.visibility == View.VISIBLE) {
            val then = state.progress?.then?.let { getString(R.string.route_then, texts.instruction(it.copy(exitSign = null))) }
            turn.bind(verb(state), texts, then)
        }
        val speedMps = fix?.speedMps?.takeIf { state.phase == SessionPhase.ACTIVE }
        val posted = Navigation.state.value.info?.speedLimitKmh?.takeIf { state.phase == SessionPhase.ACTIVE }
        speedRow.visibility = if (speedMps == null && posted == null) View.GONE else View.VISIBLE
        speed.visibility = if (speedMps == null) View.GONE else View.VISIBLE
        limit.visibility = if (posted == null) View.GONE else View.VISIBLE
        limit.contentDescription = posted?.let { getString(R.string.route_speed_kmh, it) }
        limit.invalidate()
        speedMps?.let {
            speed.text = getString(R.string.route_speed_kmh, (it * 3.6f).toInt()).replaceFirst(" ", "\n")
            speed.setTextColor(if (posted != null && it * 3.6f > posted + 3) AutoBridgeDesign.DANGER else AutoBridgeDesign.TEXT)
        }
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
                setPadding(dp(6), 0, dp(6), 0)
                setAutoSizeTextTypeUniformWithConfiguration(11, 17, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                bar.addView(this, LinearLayout.LayoutParams(0, dp(48), 1f))
            }
        }
        bar.addView(AutoBridgeDesign.pill(this, getString(R.string.route_end)) { NativeNavigation.stop() }
            // Not the filled button: ending the trip is the last thing to press by accident.
            .apply { (this as TextView).setTextColor(AutoBridgeDesign.DANGER); minimumHeight = dp(48); minimumWidth = dp(80) })
        sheet.addView(bar)
        energyLine = line("", muted = true)
        sheet.addView(energyLine)
    }

    private fun fillSheet(state: SessionState) {
        sheet.removeAllViews()
        footer.removeAllViews()
        tripValues = emptyList()
        offlineLine = null
        energyLine = null
        statusLine = line("", muted = true)
        sheet.addView(statusLine)
        state.error?.let { sheet.addView(line(RouteStatus.error(this, it))) }
        note?.let { sheet.addView(line(it)) }
        when (state.phase) {
            SessionPhase.IDLE -> idle()
            SessionPhase.ROUTING -> header(state.destination?.label.orEmpty().substringBefore(", ")) { NativeNavigation.stop() }
            SessionPhase.PREVIEW -> preview(state)
            SessionPhase.ACTIVE, SessionPhase.ARRIVED -> {
                picked?.takeIf { state.phase == SessionPhase.ACTIVE }?.let(::stopCard)
                tripBar()
            }
        }
    }

    /** Where to, the ways there, and one large button to go. */
    private fun preview(state: SessionState) {
        val parts = state.destination?.label.orEmpty().split(", ")
        header(parts.first()) { NativeNavigation.stop() }
        val away = state.destination?.let { to -> LocationFeed.fix.value?.point?.let { texts.distance(Geo.distance(it, to.point)) } }
        listOfNotNull(away, parts.drop(1).joinToString(", ").takeIf { it.isNotBlank() })
            .takeIf { it.isNotEmpty() }?.let { sheet.addView(line(it.joinToString(" · "), muted = true)) }
        state.route?.let { OfflineStatus.source(this, it) }?.let { sheet.addView(line(it, muted = true)) }
        add(line(getString(R.string.route_choose), muted = true))
        state.routes.withIndex().sortedBy { it.value.durationSec }.forEach { (index, route) -> add(option(state, index, route)) }
        // In landscape the card is short, so the buttons scroll with the routes and leave them room.
        val foot = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) sheet else footer
        foot.addView(startButton(), LinearLayout.LayoutParams(-1, dp(64)).apply { topMargin = dp(8) })
        foot.addView(line(getString(R.string.route_cancel), muted = true).apply {
            textSize = 16f
            typeface = dev.autobridge.ui.AppFonts.medium()
            gravity = Gravity.CENTER
            background = AutoBridgeDesign.tappable(context, AutoBridgeDesign.SURFACE, 24, stroke = android.graphics.Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            setOnClickListener { NativeNavigation.stop() }
        }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(4); bottomMargin = dp(4) })
    }

    private fun startButton() = LinearLayout(this).apply {
        gravity = Gravity.CENTER
        background = AutoBridgeDesign.tappable(context, AutoBridgeDesign.ACCENT, 32, android.graphics.Color.WHITE, AutoBridgeDesign.ACCENT)
        isClickable = true
        isFocusable = true
        contentDescription = getString(R.string.route_start)
        setOnClickListener {
            NativeNavigation.start()
            map?.recenter()
        }
        addView(android.widget.ImageView(context).apply {
            setImageResource(R.drawable.ic_menu_navigation)
            imageTintList = android.content.res.ColorStateList.valueOf(AutoBridgeDesign.INK)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(10) })
        addView(line(getString(R.string.route_start)).apply {
            textSize = 20f
            typeface = dev.autobridge.ui.AppFonts.bold()
            setTextColor(AutoBridgeDesign.INK)
        })
    }

    /** One offered route: how long it takes, how far and what it costs; then what sets it apart. The chosen one is outlined. */
    private fun option(state: SessionState, index: Int, route: Route) = LinearLayout(this).apply {
        val chosen = index == state.selected
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(64)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = AutoBridgeDesign.tappable(context, if (chosen) AutoBridgeDesign.SURFACE_RAISED else AutoBridgeDesign.SURFACE, 16,
            stroke = if (chosen) AutoBridgeDesign.ACCENT else AutoBridgeDesign.HAIRLINE)
        isFocusable = true
        isSelected = chosen
        setOnClickListener { NativeNavigation.session.select(index) }
        val toll = if (route.hasToll) getString(R.string.route_has_toll)
        else getString(R.string.route_no_toll).takeIf { state.routes.any { it.hasToll } }
        val time = texts.duration(route.durationSec)
        val summary = android.text.SpannableString((listOfNotNull(time, texts.distance(route.distanceM), toll)).joinToString(" · ")).apply {
            fun mark(what: Any) = setSpan(what, 0, time.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            mark(android.text.style.AbsoluteSizeSpan(22, true))
            mark(android.text.style.StyleSpan(android.graphics.Typeface.BOLD))
            if (chosen) mark(android.text.style.ForegroundColorSpan(AutoBridgeDesign.ACCENT))
        }
        addView(line("").apply {
            text = summary
            maxLines = 2
        }, LinearLayout.LayoutParams(-1, -2))
        val several = state.routes.size > 1
        val facts = listOfNotNull(
            getString(R.string.route_arrive_at, texts.arrivalTime(route.durationSec)),
            getString(R.string.route_fastest).takeIf { several && route === state.routes.minBy { it.durationSec } },
            getString(R.string.route_shortest).takeIf { several && route === state.routes.minBy { it.distanceM } }
        )
        addView(line(facts.joinToString(" · "), muted = true).oneLine(), LinearLayout.LayoutParams(-1, -2))
    }

    /** What the card is about, and a cross that closes it. */
    private fun header(title: String, onClose: () -> Unit) = sheet.addView(LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(line(title, title = true).apply {
            textSize = 20f
            typeface = dev.autobridge.ui.AppFonts.bold()
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(icon(R.drawable.ic_browser_close, R.string.route_close, onClose), LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = -dp(8) })
    })

    private fun icon(picture: Int, label: Int, onClick: () -> Unit) = android.widget.ImageButton(this).apply {
        setImageResource(picture)
        imageTintList = android.content.res.ColorStateList.valueOf(AutoBridgeDesign.TEXT)
        background = null
        contentDescription = getString(label)
        setOnClickListener { onClick() }
    }

    private fun clearable() = search.text.isNotEmpty() || results != null || picked != null

    private fun showClear() {
        val full = clearable()
        clear.setImageResource(if (full) R.drawable.ic_browser_close else R.drawable.ic_browser_search)
        clear.contentDescription = getString(if (full) R.string.route_clear_search else R.string.route_search)
    }

    private fun idle() {
        val chosen = picked
        val found = results
        val routing = RouteSettings.current().routingEnabled
        when {
            !routing -> sheet.addView(line(getString(R.string.route_enable_routing_caption), muted = true))
            chosen != null -> placeCard(chosen)
            searching -> sheet.addView(line(getString(R.string.route_searching), muted = true))
            found != null -> {
                header(resultsTitle) {
                    results = null
                    render()
                }
                if (found.isEmpty()) sheet.addView(line(getString(R.string.route_no_results), muted = true))
                if (resultsOffline) sheet.addView(line(getString(R.string.search_offline), muted = true))
                found.forEachIndexed { index, it -> add(view(Row(it, number = index + 1))) }
                if (offersGoogle() && askedGoogle.isNotEmpty()) {
                    add(further(getString(R.string.search_google_for, askedGoogle), R.drawable.ic_menu_pin) { google(askedGoogle) })
                }
            }
            else -> {
                val saved = saved()
                if (saved.isEmpty()) sheet.addView(line(getString(R.string.route_start_hint), muted = true))
                NativeNavigation.interrupted.value?.let { trip ->
                    add(LinearLayout(this).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        addView(AutoBridgeDesign.pill(context, "${getString(R.string.route_resume)} · ${trip.destination.label.substringBefore(", ")}", primary = true) {
                            scope.launch {
                                if (!NativeNavigation.resume()) note = getString(R.string.route_no_position)
                                render()
                            }
                        }.apply { minimumHeight = dp(52) }, LinearLayout.LayoutParams(0, -2, 1f))
                        addView(icon(R.drawable.ic_browser_close, R.string.route_forget) {
                            NativeNavigation.forgetInterrupted()
                            render()
                        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })
                    })
                }
                // Home and work get a button each; the rest of the same eight are listed under them.
                val (fixed, others) = saved.take(8).partition { it.title == R.string.route_home || it.title == R.string.route_work }
                if (fixed.isNotEmpty()) add(LinearLayout(this).apply {
                    fixed.forEachIndexed { index, row ->
                        addView(shortcut(row), LinearLayout.LayoutParams(0, -1, 1f).apply { if (index > 0) marginStart = dp(8) })
                    }
                })
                if (others.isNotEmpty()) add(line(getString(R.string.route_recent_favorites), muted = true))
                others.forEach { add(view(it)) }
                if (BuildConfig.OFFLINE_ROUTING) {
                    offlineLine = AutoBridgeDesign.pill(this, "") { startActivity(OfflineMapsActivity.intent(this)) }
                        .apply { minimumHeight = dp(48) } as TextView
                    footer.addView(offlineLine, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(12) })
                }
            }
        }
    }

    /** Home or work: one of the two places gone to most, as a large button. */
    private fun shortcut(row: Row) = LinearLayout(this).apply {
        val name = getString(row.title!!)
        val away = LocationFeed.fix.value?.point?.let { texts.distance(Geo.distance(it, row.place.point)) }
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(64)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = AutoBridgeDesign.tappable(context, AutoBridgeDesign.SURFACE_RAISED, 16)
        isFocusable = true
        setOnClickListener { choose(row, name) }
        addView(picture(row.picture), LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(10) })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(line(name, title = true).oneLine())
            addView(line(away ?: row.place.label.substringBefore(", "), muted = true).oneLine())
        }, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun choose(row: Row, name: String) {
        pick(row.place)
        // One chosen from the suggestions: the box says which. From results it keeps what was asked.
        if (results == null) search.setText(name)
    }

    /** Name, how far and where; then one large way to go, and the lesser choices side by side. */
    /** A place looked at on the way, above the trip it could be added to. */
    private fun stopCard(place: Destination) {
        placeLines(place) {
            picked = null
            render()
        }
        add(AutoBridgeDesign.pill(this, getString(R.string.route_stop_here), primary = true) { stopAt(place) }
            .apply { minimumHeight = dp(56); (this as TextView).textSize = 16f })
    }

    private fun placeLines(place: Destination, onClose: () -> Unit) {
        val parts = place.label.split(", ")
        header(parts.first(), onClose)
        LocationFeed.fix.value?.point?.let {
            sheet.addView(line(texts.distance(Geo.distance(it, place.point))).apply { setTextColor(AutoBridgeDesign.ACCENT) })
        }
        parts.drop(1).joinToString(", ").takeIf { it.isNotBlank() }?.let { sheet.addView(line(it, muted = true)) }
    }

    /** Open or closed and the hours, where OpenStreetMap has them. */
    private fun hourLines(place: Destination) {
        detailsOf(place)?.hours?.let { hours ->
            val now = Calendar.getInstance()
            // Far away it may be another hour of the day.
            val near = LocationFeed.fix.value?.point?.let { Geo.distance(it, place.point) < SAME_CLOCK_M } == true
            val open = if (near) OpeningHours.isOpen(hours, (now[Calendar.DAY_OF_WEEK] + 5) % 7, now[Calendar.HOUR_OF_DAY] * 60 + now[Calendar.MINUTE]) else null
            open?.let {
                sheet.addView(line(getString(if (it) R.string.search_open else R.string.search_closed)).apply {
                    setTextColor(if (it) AutoBridgeDesign.ACCENT else AutoBridgeDesign.DANGER)
                })
            }
            val words = listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su", "PH", "off").zip(resources.getStringArray(R.array.search_hours_words)).toMap()
            sheet.addView(line(if (hours == "24/7") getString(R.string.search_always_open) else OpeningHours.readable(hours, words), muted = true))
        }
    }

    private fun detailsOf(place: Destination) = details?.takeIf { it.first == place.point }?.second

    /** Ways to reach the place, or to see more of it. */
    private fun ways(place: Destination) {
        val known = detailsOf(place)
        val ways = listOfNotNull(
            known?.phone?.let { R.string.search_call to { reach(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", it, null))) } },
            known?.website?.let { R.string.search_website to { reach(Intent(Intent.ACTION_VIEW, Uri.parse(it))) } },
            (R.string.search_reviews to { GoogleSearch.show(this, place) })
                .takeIf { RouteSettings.current().searchMode != SearchMode.OSM && NativeNavigation.online }
        )
        if (ways.isEmpty()) return
        add(LinearLayout(this).apply {
            ways.forEachIndexed { index, (label, act) ->
                addView(AutoBridgeDesign.pill(context, getString(label)) { act() }.apply { minimumHeight = dp(48) },
                    LinearLayout.LayoutParams(0, -2, if (label == R.string.search_reviews) 2f else 1f).apply { if (index > 0) marginStart = dp(8) })
            }
        })
    }

    private fun reach(intent: Intent) {
        try {
            startActivity(intent)
        } catch (none: android.content.ActivityNotFoundException) {
            Toast.makeText(this, R.string.search_no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadDetails(point: GeoPoint, osmId: String) {
        detailing?.cancel()
        detailing = scope.launch {
            val found = NativeNavigation.places.details(osmId)?.takeUnless { it.isEmpty } ?: return@launch
            if (picked?.point != point) return@launch
            details = point to found
            render()
        }
    }

    private fun placeCard(place: Destination) {
        placeLines(place) {
            picked = null
            // Back among the others it was one of.
            frameResults()
            render()
        }
        hourLines(place)
        add(LinearLayout(this).apply {
            addView(AutoBridgeDesign.pill(context, getString(R.string.route_go), primary = true) { go(place) }
                .apply { minimumHeight = dp(56); (this as TextView).textSize = 16f }, LinearLayout.LayoutParams(0, -2, 2f).apply { marginEnd = dp(8) })
            addView(AutoBridgeDesign.pill(context, getString(R.string.route_save)) { save(place) }
                .apply { minimumHeight = dp(56) }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        ways(place)
        // With the car connected its map shows whatever is planned here; before that, the place can wait for it.
        if (!RuntimeContextStore.context.value.connected) add(AutoBridgeDesign.pill(this, getString(R.string.route_send_to_car)) {
            scope.launch {
                NativeNavigation.sendToCar(place, connected = false)
                Toast.makeText(this@NavigationMapActivity, R.string.route_send_waiting, Toast.LENGTH_LONG).show()
                picked = null
                render()
            }
        }.apply { minimumHeight = dp(48) })
    }

    private fun save(place: Destination) {
        val kept = SavedPlaces.favorites(this).any { it.point == place.point }
        val choices = listOf<Pair<Int, () -> Unit>>(
            R.string.route_save_home to { SavedPlaces.setHome(this, place) },
            R.string.route_save_work to { SavedPlaces.setWork(this, place) },
            if (kept) R.string.route_unsave to { SavedPlaces.removeFavorite(this, place) }
            else R.string.route_save_favorite to { SavedPlaces.addFavorite(this, place) }
        )
        menu = AlertDialog.Builder(this).setTitle(place.label.substringBefore(", "))
            .setItems(choices.map { getString(it.first) }.toTypedArray()) { _, which ->
                choices[which].second()
                Toast.makeText(this, if (choices[which].first == R.string.route_unsave) R.string.route_unsaved else R.string.route_saved, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** One press, one search of that kind round here; nothing is sent while typing. */
    private fun categories(): View = android.widget.HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        clipToPadding = false
        val row = LinearLayout(context)
        listOf(
            Triple("fuel", R.string.route_near_fuel, R.drawable.ic_car_fuel),
            Triple("parking", R.string.route_near_parking, R.drawable.ic_car_parking),
            Triple("cafe", R.string.route_near_cafe, R.drawable.ic_browser_support),
            Triple("restaurant", R.string.route_near_food, R.drawable.ic_map_food),
            Triple("charging_station", R.string.route_near_charging, R.drawable.ic_map_charging)
        ).forEach { (kind, label, picture) ->
            row.addView((AutoBridgeDesign.pill(context, getString(label)) { near(kind, label) } as TextView).apply {
                minimumHeight = dp(48)
                textSize = 14f
                val side = dp(20)
                setCompoundDrawablesRelative(getDrawable(picture)!!.mutate().apply {
                    setTint(AutoBridgeDesign.ACCENT)
                    setBounds(0, 0, side, side)
                }, null, null, null)
                compoundDrawablePadding = dp(6)
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        }
        addView(row)
    }

    /** Round where to search: the part of the map moved to, or the phone while that is in the same town. */
    private fun around(): GeoPoint? {
        val here = LocationFeed.fix.value?.point
        val there = map?.lookingAt ?: return here
        return if (here != null && Geo.distance(here, there) < ELSEWHERE_M) here else there
    }

    private fun near(kind: String, label: Int) {
        val here = around()
        if (here == null) {
            note = getString(R.string.route_no_position)
            render()
            return
        }
        askedGoogle = getString(label)
        look(getString(if (here == LocationFeed.fix.value?.point) R.string.route_near_title else R.string.search_near_map, getString(label))) { NativeNavigation.places.nearby(kind, here, getString(label)) }
    }

    /** The server's label is the whole address; its first parts name the place. */
    private fun short(label: String) = label.split(", ").take(3).joinToString(", ")

    /** A place to choose. [number] is the one its pin on the map carries; [title] says what it is to the user. */
    private class Row(val place: Destination, val picture: Int = R.drawable.ic_menu_pin, val title: Int? = null, val number: Int? = null)

    /** The user's own places, those set by hand first. */
    private fun saved(): List<Row> = (
        listOfNotNull(
            SavedPlaces.home(this)?.let { Row(it, R.drawable.ic_car_home, R.string.route_home) },
            SavedPlaces.work(this)?.let { Row(it, R.drawable.ic_menu_luggage, R.string.route_work) }
        ) + SavedPlaces.favorites(this).map { Row(it, R.drawable.ic_browser_star) } +
            SavedPlaces.recent(this).map { Row(it, R.drawable.ic_browser_history) }
        ).distinctBy { it.place.point }

    /** Name first and large, where it is under it, how far at the end: scanned, not read. */
    private fun view(row: Row, typed: String = ""): View {
        val away = LocationFeed.fix.value?.point?.let { texts.distance(Geo.distance(it, row.place.point)) }
        val name = short(row.place.label)
        val parts = row.title?.let { listOf(getString(it), name) } ?: name.split(", ", limit = 2)
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(12), dp(8), dp(14), dp(8))
            background = AutoBridgeDesign.tappable(context, AutoBridgeDesign.SURFACE_RAISED, 16)
            isFocusable = true
            setOnClickListener { choose(row, parts[0]) }
            addView(if (row.number != null) line("${row.number}").apply {
                gravity = Gravity.CENTER
                setTextColor(AutoBridgeDesign.INK)
                background = AutoBridgeDesign.surface(context, AutoBridgeDesign.DANGER, 14, exact = true)
            } else picture(row.picture), LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(12) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(line(parts[0], title = true).oneLine().apply { text = marked(parts[0], typed) })
                parts.getOrNull(1)?.let { addView(line(it, muted = true).oneLine()) }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            away?.let {
                addView(line(it).apply { setTextColor(AutoBridgeDesign.ACCENT) },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
            }
        }
    }

    private fun picture(resource: Int) = android.widget.ImageView(this).apply {
        setImageResource(resource)
        imageTintList = android.content.res.ColorStateList.valueOf(AutoBridgeDesign.ACCENT)
        setPadding(dp(3), dp(3), dp(3), dp(3))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** The letters already typed, picked out in the name. */
    private fun marked(name: String, typed: String): CharSequence {
        val at = if (typed.isBlank()) -1 else name.indexOf(typed.trim(), ignoreCase = true)
        if (at < 0) return name
        return android.text.SpannableString(name).apply {
            setSpan(android.text.style.ForegroundColorSpan(AutoBridgeDesign.ACCENT), at, at + typed.trim().length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    // ----- Suggestions while typing -----

    /**
     * The user's own places at once, and the search server's a moment after the typing pauses. With
     * no answer from it the names on the map at hand stand in.
     */
    private fun offer(typed: String) {
        asking?.cancel()
        val text = typed.trim()
        val own = saved().let { all ->
            if (text.isEmpty()) all else {
                val wanted = PlaceSuggester.matching(all.map { it.place }, text)
                all.filter { it.title != null && getString(it.title).startsWith(text, ignoreCase = true) } +
                    wanted.mapNotNull { place -> all.firstOrNull { it.place == place } }
            }.distinct()
        }.take(if (text.isEmpty()) 8 else 3)
        val asks = text.length >= PlaceSuggester.MIN_LETTERS && NominatimGeocoder.coordinates(text) == null
        fillOffers(text, own, emptyList(), waiting = asks)
        if (!asks) return
        asking = scope.launch {
            delay(PlaceSuggester.PAUSE_MS)
            // In Google's mode nothing typed goes to another server; the names on the phone still help.
            val network = RouteSettings.current().let { it.suggest && it.searchMode != SearchMode.GOOGLE }
            val found = NativeNavigation.places.suggest(text, around(), network)
            // With no index of a downloaded map, the names in the tiles at hand.
            val more = if (found == null || found.isEmpty() && !OfflineNames.ready) map?.named(text).orEmpty() else found
            remember(more)
            // Google's list stays whole: neighbours in one building are different places to it.
            fillOffers(text, own, more.filter { new -> new.source == PlaceSource.GOOGLE || own.none { Geo.distance(it.place.point, new.place.point) < 50 } }
                .map { Row(it.place, picture(it.kind)) }, waiting = false)
        }
    }

    private fun remember(places: List<Suggestion>) {
        if (identities.size > 200) identities.clear()
        places.forEach { found -> found.osmId?.let { identities[found.place.point] = it } }
    }

    private fun fillOffers(typed: String, own: List<Row>, found: List<Row>, waiting: Boolean) {
        offers.removeAllViews()
        fun put(view: View) = offers.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        fun quiet(text: Int) = put(line(getString(text), muted = true).apply { setPadding(dp(12), dp(10), dp(12), dp(10)) })
        (own + found).forEach { put(view(it, typed)) }
        when {
            typed.isEmpty() && own.isEmpty() -> quiet(R.string.route_type_hint)
            waiting && own.isEmpty() -> quiet(R.string.route_searching)
            typed.length >= PlaceSuggester.MIN_LETTERS && !waiting && own.isEmpty() && found.isEmpty() -> quiet(R.string.route_no_suggestions)
        }
        if (typed.isEmpty()) return
        val google = googleFirst()
        if (!google) put(further(getString(R.string.route_search_all, typed), R.drawable.ic_browser_search) { run(typed) })
        if (google || offersGoogle()) put(further(getString(R.string.search_google_for, typed), R.drawable.ic_menu_pin) { google(typed) })
    }

    /** The last row of a list: the same words, asked elsewhere. */
    private fun further(label: String, picture: Int, onClick: () -> Unit) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56)
        setPadding(dp(12), dp(8), dp(14), dp(8))
        background = AutoBridgeDesign.tappable(context, AutoBridgeDesign.SURFACE, 16)
        isFocusable = true
        setOnClickListener { onClick() }
        addView(picture(picture), LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(12) })
        addView(line(label).oneLine().apply {
            textSize = 16f
            setTextColor(AutoBridgeDesign.ACCENT)
        }, LinearLayout.LayoutParams(0, -2, 1f))
    }

    // Google needs a network; without one every mode falls back on what is on the phone.
    private fun googleFirst() = RouteSettings.current().searchMode == SearchMode.GOOGLE && NativeNavigation.online
    private fun offersGoogle() = RouteSettings.current().searchMode == SearchMode.HYBRID && NativeNavigation.online

    private fun google(query: String) {
        askedGoogle = query
        hideKeyboard()
        render()
        GoogleSearch.open(this, query, LocationFeed.fix.value?.point, REQUEST_GOOGLE)
    }

    @Deprecated("The plain Activity result, as the rest of the app uses it")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_GOOGLE && resultCode == RESULT_OK) GoogleSearch.chosen(this, askedGoogle, data)?.let(::pick)
    }

    private fun picture(kind: String?): Int = when (kind) {
        "fuel" -> R.drawable.ic_car_fuel
        "charging_station" -> R.drawable.ic_map_charging
        "parking" -> R.drawable.ic_car_parking
        "restaurant", "fast_food", "food_court" -> R.drawable.ic_map_food
        "cafe" -> R.drawable.ic_browser_support
        else -> R.drawable.ic_menu_pin
    }

    private fun TextView.oneLine() = apply {
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    /** North is not at the top, which the compass is there to say. */
    private fun turned(routeMap: RouteMap) = routeMap.bearing.let { it > 2f && it < 358f }

    /** Only what the moment needs: how the map is seen, the whole way, and the way back to the vehicle. */
    private fun fillTools(state: SessionState) {
        tools.removeAllViews()
        compass = null
        val routeMap = map ?: return
        val driving = state.phase == SessionPhase.ACTIVE
        // Smaller in landscape, so the column fits the shorter screen.
        val side = dp(if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) 48 else 52)
        fun round(button: View, label: Int, onClick: () -> Unit) {
            button.contentDescription = getString(label)
            button.background = AutoBridgeDesign.tappable(this, AutoBridgeDesign.SURFACE, 26)
            button.elevation = dp(3).toFloat()
            button.setOnClickListener { onClick() }
            tools.addView(button, LinearLayout.LayoutParams(side, side).apply { topMargin = dp(10) })
        }
        if (!searchOpen && state.phase == SessionPhase.IDLE) round(MapGlyph(this, MapGlyph.Kind.SEARCH), R.string.route_search) {
            searchOpen = true
            render()
            search.requestFocus()
            getSystemService(InputMethodManager::class.java).showSoftInput(search, 0)
        }
        if (turned(routeMap) && !(driving && routeMap.following)) {
            val needle = MapGlyph(this, MapGlyph.Kind.COMPASS)
            round(needle, R.string.route_heading_up) {
                RouteSettings.update(this) { it.copy(headingUp = !it.headingUp) }
                map?.recenter()
            }
            compass = needle
        }
        round(MapGlyph(this, MapGlyph.Kind.LAYERS), R.string.route_view) { view() }
        if (driving && routeMap.following) round(MapGlyph(this, MapGlyph.Kind.OVERVIEW), R.string.route_overview) {
            map?.overview()
            render()
        }
        when {
            driving && !routeMap.following -> tools.addView(
                AutoBridgeDesign.pill(this, getString(R.string.route_follow), primary = true) {
                    map?.recenter()
                    render()
                }.apply { minimumHeight = dp(52); elevation = dp(3).toFloat() },
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
            !driving && state.phase != SessionPhase.PREVIEW ->
                round(MapGlyph(this, MapGlyph.Kind.LOCATE), R.string.route_recenter) {
                    map?.recenter()
                    searchOpen = true
                    render()
                }
        }
    }

    /** How the map looks, as switches, then where else to go from here. Read at a glance: an icon each, tall rows. */
    private fun view() {
        val config = RouteSettings.current()
        val state = NativeNavigation.session.state.value
        val sheet = BottomSheet(this, getString(R.string.route_view))
        val rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        fun add(view: View, side: Int = 0, top: Int = 0) = rows.addView(view, LinearLayout.LayoutParams(-1, -2).apply {
            marginStart = dp(side)
            marginEnd = dp(side)
            topMargin = dp(top)
        })
        fun glyph(resource: Int) = getDrawable(resource)!!.mutate().apply {
            setTint(AutoBridgeDesign.ACCENT)
            setBounds(0, 0, dp(24), dp(24))
        }
        fun image(resource: Int) = android.widget.ImageView(this).apply {
            setImageDrawable(glyph(resource))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        fun label(text: Int) = line(getString(text)).apply { textSize = 16f }
        fun switch(label: Int, picture: Int, on: Boolean, change: (RouteConfig, Boolean) -> RouteConfig) =
            add(android.widget.Switch(this).apply {
                setText(label)
                textSize = 16f
                setTextColor(AutoBridgeDesign.TEXT)
                minHeight = dp(56)
                setPadding(dp(24), dp(8), dp(24), dp(8))
                setCompoundDrawablesRelative(glyph(picture), null, null, null)
                compoundDrawablePadding = dp(16)
                switchPadding = dp(12)
                background = BottomSheet.ripple()
                isChecked = on
                dev.autobridge.ui.SettingsUi.tintSwitch(this)
                setOnCheckedChangeListener { _, now -> toggle { change(it, now) } }
            })
        fun row(picture: Int, label: Int, trailing: List<View>, onClick: () -> Unit) = add(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(24), dp(8), dp(24), dp(8))
            background = BottomSheet.ripple()
            isFocusable = true
            setOnClickListener {
                sheet.dismiss()
                onClick()
            }
            addView(image(picture), LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
            addView(label(label), LinearLayout.LayoutParams(0, -2, 1f))
            trailing.forEach {
                addView(it, (it.layoutParams as? LinearLayout.LayoutParams ?: LinearLayout.LayoutParams(-2, -2)).apply { marginStart = dp(8) })
            }
            addView(line("›", muted = true).apply {
                textSize = 20f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
        })
        add(line(getString(R.string.route_view_display), muted = true).apply {
            setPadding(dp(24), dp(4), dp(24), dp(4))
            isAccessibilityHeading = true
        })
        switch(R.string.route_view_perspective, R.drawable.ic_map_3d, config.perspective) { it, on -> it.copy(perspective = on) }
        switch(R.string.route_view_heading_up, R.drawable.ic_menu_navigation, config.headingUp) { it, on -> it.copy(headingUp = on) }
        switch(R.string.route_view_floating, R.drawable.ic_menu_map, config.floatingMap) { it, on -> it.copy(floatingMap = on) }
        if (state.phase == SessionPhase.ACTIVE && pipAvailable()) add(LinearLayout(this).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(56)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = AutoBridgeDesign.tappable(context, AutoBridgeDesign.tint(AutoBridgeDesign.ACCENT, 0.14f), 16,
                stroke = AutoBridgeDesign.tint(AutoBridgeDesign.ACCENT, 0.4f))
            isFocusable = true
            setOnClickListener {
                sheet.dismiss()
                enterPip()
            }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Button::class.java.name
                }
            }
            addView(image(R.drawable.ic_nav_pip), LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(10) })
            addView(label(R.string.route_pip).apply {
                setTextColor(AutoBridgeDesign.ACCENT)
                typeface = dev.autobridge.ui.AppFonts.medium()
            })
        }, side = 16, top = 8)
        // Keeps the hairline height the divider comes with.
        rows.addView(dev.autobridge.ui.SettingsUi.divider(this).apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8) })
        if (BuildConfig.OFFLINE_ROUTING) {
            val status = OfflineStatus.here(this, LocationFeed.fix.value?.point)
            val trailing = listOfNotNull(
                View(this).apply {
                    background = AutoBridgeDesign.surface(context, AutoBridgeDesign.ACCENT_ONLINE, 4, AutoBridgeDesign.ACCENT_ONLINE, exact = true)
                    layoutParams = LinearLayout.LayoutParams(dp(8), dp(8))
                }.takeIf { status == getString(R.string.offline_status_ready) },
                // Wraps rather than crowding out the row's name at a large font size.
                line(status, muted = true).apply { maxWidth = dp(140) }
            )
            row(R.drawable.ic_browser_download, R.string.offline_title, trailing) {
                startActivity(OfflineMapsActivity.intent(this))
            }
        }
        row(R.drawable.ic_browser_settings, R.string.route_settings, emptyList()) {
            startActivity(NativeNavigationActivity.intent(this))
        }
        options = sheet
        // Scrolls in landscape and at a large font size, under a header that stays put.
        sheet.show(ScrollView(this).apply { addView(rows) })
    }
    private fun toggle(change: (RouteConfig) -> RouteConfig) {
        RouteSettings.update(this, change)
        map?.applyStyle(HomeDashboardLook.current().palette)
        map?.recenter()
    }

    // ----- Actions -----

    /** [shared] words came from another map, Google's mostly, and are not sent back there. */
    private fun run(query: String, shared: Boolean = false) {
        if (query.isBlank()) return
        // A pair of numbers is a spot on the map already.
        NominatimGeocoder.coordinates(query)?.let { return dropPin(it) }
        if (!shared && googleFirst()) return google(query.trim())
        askedGoogle = query.trim()
        look("“${query.trim()}”") { NativeNavigation.places.search(query, around()) }
    }

    private fun frameResults() {
        toFrame = results?.map { it.point }?.takeIf { it.isNotEmpty() }
    }

    private fun look(title: String, find: suspend () -> FoundPlaces) {
        picked = null
        note = null
        searching = true
        hideKeyboard()
        render()
        scope.launch {
            try {
                val found = find()
                remember(found.places)
                results = found.places.map { it.place }
                resultsOffline = found.offline
                resultsTitle = title
                frameResults()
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
        identities[place.point]?.let { loadDetails(place.point, it) }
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

    /** A place on the map: what the map knows at once, its address when the server answers. */
    private fun openPlace(tapped: TappedPlace) {
        val phase = NativeNavigation.session.state.value.phase
        if (phase != SessionPhase.IDLE && phase != SessionPhase.ACTIVE) return
        val place = tapped.destination(this)
        if (phase == SessionPhase.IDLE) pick(place) else {
            // On the way the map stays with the vehicle.
            picked = place
            render()
        }
        scope.launch {
            val found = runCatching { NativeNavigation.search().at(tapped.point) }.getOrNull() ?: return@launch
            if (picked == place) {
                picked = TappedPlace.withAddress(place, found.place)
                render()
                // Only of the place itself: the nearest thing may be the shop next door.
                val same = tapped.name != null && PlaceText.squeeze(tapped.name) == PlaceText.squeeze(found.name)
                if (same && phase == SessionPhase.IDLE) found.osmId?.let { loadDetails(place.point, it) }
            }
        }
    }

    /** The trip again by way of [place], shown as any route is before it is started. */
    private fun stopAt(place: Destination) {
        val state = NativeNavigation.session.state.value
        val destination = state.destination ?: return
        scope.launch {
            if (NativeNavigation.plan(destination, listOf(place) + state.remainingWaypoints)) picked = null
            else note = getString(R.string.route_no_position)
            render()
        }
    }

    private fun go(place: Destination) = NavigationProviders.go(this, place) { plan(place) }

    private fun plan(place: Destination) {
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
        typing = false
        asking?.cancel()
        search.clearFocus()
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(search.windowToken, 0)
    }

    /** Back ends the typing, then closes the picked place, then the search results, and only then the screen. */
    private fun goBack() {
        if (typing) {
            hideKeyboard()
            return render()
        }
        if (picked == null && results == null) return SystemBack.finishFromBack(this)
        if (picked != null) {
            picked = null
            frameResults()
        } else results = null
        render()
    }

    // Older devices only; the rest come through [SystemBack]. See its table.
    @Deprecated("Back is handled by SystemBack where the platform no longer calls this", ReplaceWith("goBack()"))
    @Suppress("DEPRECATION")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() = goBack()

    private fun add(view: View) = sheet.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

    private fun line(value: String, title: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        text = value
        textSize = if (title) 17f else 14f
        setTextColor(if (muted) AutoBridgeDesign.TEXT_MUTED else AutoBridgeDesign.TEXT)
    }

    companion object {
        /** The keyboard slides away in about this long. */
        private const val SETTLE_MS = 350L

        private const val REQUEST_GOOGLE = 2

        /** Moved farther than this, the map is about somewhere else than where the phone is. */
        private const val ELSEWHERE_M = 5_000.0

        /** Within this the clock on the wall is taken to be the phone's. */
        private const val SAME_CLOCK_M = 300_000.0
        /** Text another app shared, holding a link to a place. */
        const val EXTRA_SHARED = "shared"

        /** True while the map is in Android's floating window, so no second one is drawn over a page. */
        val pip = kotlinx.coroutines.flow.MutableStateFlow(false)

        fun intent(context: Context): Intent = Intent(context, NavigationMapActivity::class.java)
    }
}
