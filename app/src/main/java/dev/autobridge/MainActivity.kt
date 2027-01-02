package dev.autobridge

import dev.autobridge.R
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import dev.autobridge.apps.AppListFilter
import dev.autobridge.apps.AppProfileCycle
import dev.autobridge.apps.InstalledApp
import dev.autobridge.apps.InstalledAppRepository
import dev.autobridge.apps.MirrorContentPolicy
import dev.autobridge.apps.PerAppProfileStore
import dev.autobridge.apps.QuickAppLauncher
import dev.autobridge.apps.QuickAppsStore
import dev.autobridge.apps.SmartModeResolver
import dev.autobridge.core.consent.PermissionDisclosure
import dev.autobridge.core.datastore.SessionRestoreStore
import dev.autobridge.core.model.AppProfile
import dev.autobridge.core.model.AudioMode
import dev.autobridge.core.model.AutoBridgeMode
import dev.autobridge.core.model.Environment
import dev.autobridge.core.model.Feature
import dev.autobridge.core.model.ResolutionPreset
import dev.autobridge.core.model.RotationMode
import dev.autobridge.core.model.RuntimeContext
import dev.autobridge.core.model.ScaleMode
import dev.autobridge.core.model.VehicleState
import dev.autobridge.core.policy.FeaturePolicy
import dev.autobridge.core.state.RuntimeContextStore
import dev.autobridge.design.DesignTokens
import dev.autobridge.design.ThemeHolder
import dev.autobridge.i18n.AppLocale
import dev.autobridge.ui.AutoBridgePhoneTheme
import dev.autobridge.remote.RemoteRuntime
import dev.autobridge.display.MirrorDiagnostics
import dev.autobridge.display.MirrorOrientationController
import dev.autobridge.display.OrientationMonitor
import dev.autobridge.display.ScreenOffController
import dev.autobridge.display.ScreenPowerController
import dev.autobridge.logging.StructuredLog
import dev.autobridge.diagnostics.CrashReportStore
import dev.autobridge.display.SurfaceProfile
import dev.autobridge.entertainment.BrowserLauncher
import dev.autobridge.input.AccessibilityInputBackend
import dev.autobridge.input.ShizukuInputBackend
import dev.autobridge.input.TouchRouter
import dev.autobridge.media.MediaPlaybackClient
import dev.autobridge.mirror.MirrorCoordinator
import dev.autobridge.mirror.ProjectionService
import dev.autobridge.mirror.ReconnectTracker
import dev.autobridge.safety.DevMode
import dev.autobridge.safety.MockVehicleStateProvider
import dev.autobridge.safety.ParkingStateStore
import dev.autobridge.settings.MirrorSettings
import dev.autobridge.settings.SettingsStore
import dev.autobridge.ui.PhoneNav
import dev.autobridge.update.UpdateChecker
import rikka.shizuku.Shizuku
import dev.autobridge.ui.AppFonts

/** Phone destinations are defined (and unit-tested) in [PhoneNav]. */
private typealias PhoneScreen = PhoneNav.Route

/**
 * How another Activity (the browser's "Now playing" / "Agent" actions, say) opens a running or
 * fresh [MainActivity] straight to one of its screens instead of landing on Home.
 *
 * [Intent.FLAG_ACTIVITY_REORDER_TO_FRONT] reuses the existing instance when MainActivity is still
 * in the task's back stack (the common case: Home opened the caller in the first place), which is
 * what makes [MainActivity.onNewIntent] run rather than a second instance being created.
 */
object MainActivityScreens {
    const val EXTRA_OPEN_SCREEN = "dev.autobridge.extra.OPEN_SCREEN"

    fun intent(context: android.content.Context, route: PhoneNav.Route): android.content.Intent =
        android.content.Intent(context, MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            .putExtra(EXTRA_OPEN_SCREEN, route.name)
}

class MainActivity : androidx.activity.ComponentActivity() {
    private companion object {
        const val REQUEST_CAPTURE = 2001
        const val REQUEST_NOTIFICATIONS = 2002
        const val REQUEST_VOICE_SEARCH = 2003

        const val GITHUB_URL = "https://github.com/guitar-dev-io/autobridge"
        const val FACEBOOK_URL = "https://www.facebook.com/share/19mw1X5Lou/"

        /** Home checks for a newer release once per app process; see [maybeCheckUpdateFromHome]. */
        var homeUpdateChecked = false

        /** A newer release found by that check, shown as Home's update card until dismissed. */
        var homeUpdate: dev.autobridge.update.UpdateChecker.Result.Available? = null

        /** A Home check is skipped when the last answer was "up to date" and is this fresh. */
        const val HOME_UPDATE_RECHECK_MS = 3 * 60 * 60 * 1000L
        const val PREFS_HOME_UPDATE = "home_update"
        const val KEY_DISMISSED_VERSION = "dismissed_version"

        const val STATE_SCREEN = "phone_screen"
        const val STATE_BACK_STACK = "phone_back_stack"
        const val STATE_APPS_FAVORITES = "apps_favorites_only"
        const val STATE_APPS_QUERY = "apps_query"

        // Follow Settings > Appearance, like AutoBridgeDesign / ComposeTokens: getters on the palette
        // ThemeHolder resolved, not compile-time constants, so the pages built from them (Mirror,
        // Input & touch, Debug, Developer...) change with the theme.
        val COLOR_BACKGROUND: Int get() = ThemeHolder.palette.background
        val COLOR_SURFACE: Int get() = ThemeHolder.palette.surface
        val COLOR_SURFACE_ALT: Int get() = ThemeHolder.palette.raised
        val COLOR_BORDER: Int get() = ThemeHolder.palette.hairline
        val COLOR_ACCENT: Int get() = ThemeHolder.palette.accent
        const val COLOR_ACCENT_DARK = DesignTokens.Phone.ACCENT_DARK
        val COLOR_TEXT: Int get() = ThemeHolder.palette.text
        val COLOR_MUTED: Int get() = ThemeHolder.palette.textSecondary
        val COLOR_SUCCESS: Int get() = ThemeHolder.palette.good
        val COLOR_WARNING: Int get() = ThemeHolder.palette.warn
    }

    /** Back stack of the phone shell; see [PhoneNav.BackStack]. */
    private var backStack = PhoneNav.BackStack()


    /** Restyles the Applications filter chips; set while that screen is built, null otherwise. */
    private var appsFilterRefresh: (() -> Unit)? = null

    private lateinit var statusView: TextView
    private lateinit var mediaPlayback: MediaPlaybackClient
    private lateinit var screenContainer: FrameLayout
    /** Live internal-state text on Advanced > Debug; null when that page is not showing. */
    private var debugStateView: TextView? = null
    private var developerLogView: TextView? = null
    private var crashReportView: TextView? = null
    private var developerMirrorEventsView: TextView? = null
    private var labSummaryView: TextView? = null
    private var pendingEntertainmentLaunch = false

    /** The home screen's now-playing bar, kept across re-renders so its ticker is not restarted. */
    private var homeMiniPlayer: dev.autobridge.ui.MiniPlayer? = null
    /** Home's radio card as it stands now; the mini player's tick keeps it current. */
    private val homeRadio = androidx.compose.runtime.mutableStateOf<dev.autobridge.ui.ResumeRadioUi?>(null)
    private var currentScreen = PhoneScreen.HOME

    /**
     * False until the first screen has actually been built. Without it the re-entry guard below
     * would swallow the initial render, because currentScreen already starts at HOME.
     */
    private var screenRendered = false
    private var selectedApp: InstalledApp? = null
    private var appsFavoritesOnly = true
    private var appSearchQuery = ""

    private val statusHandler = Handler(Looper.getMainLooper())
    private val refreshStatusRunnable = object : Runnable {
        override fun run() {
            if (::statusView.isInitialized) refreshStatus()
            // Only the internal state ticks; the logs beside it wait for REFRESH, so they can be read.
            debugStateView?.text = debugStateText()
            statusHandler.postDelayed(this, 1_000L)
        }
    }

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        runOnUiThread {
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            Toast.makeText(
                this,
                getString(
                    if (granted) R.string.input_shizuku_enabled
                    else R.string.input_shizuku_denied
                ),
                Toast.LENGTH_SHORT
            ).show()
            if (granted) ShizukuInputBackend.bind(this)
            refreshStatus()
        }
    }

    /**
     * Applies the Settings &gt; Language choice before any view or string is resolved (a no-op on
     * API 33+, where the platform has already picked the locale; see [AppLocale.rebase]), then the
     * Appearance text size ([dev.autobridge.ui.AppearanceContext]).
     */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // System and Auto modes depend on night mode and the clock, which may have moved on.
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        SettingsStore.restore(this)
        // What maintenance is due, as a notification (once a day at most; nothing without items).
        runCatching { dev.autobridge.maintenance.MaintenanceReminder.check(this) }
        // Which screens Android sees (a head unit's rear screen may or may not be one of them).
        dev.autobridge.display.DisplayInventory.log(this)
        SessionRestoreStore.restore(this)?.let { snapshot ->
            RuntimeContextStore.setCurrentFeature(snapshot.feature, snapshot.packageName)
            RuntimeContextStore.setDisplayPreferences(
                scaleMode = snapshot.scaleMode,
                rotationMode = snapshot.rotationMode,
                audioMode = snapshot.audioMode,
                fullscreen = snapshot.fullscreen
            )
        }
        if (DevMode.isEnabled) {
            MockVehicleStateProvider.start()
        }
        requestNotificationPermissionIfNeeded()
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        mediaPlayback = MediaPlaybackClient(this)
        mediaPlayback.connect(onConnected = {
            if (::statusView.isInitialized || debugStateView != null) refreshStatus()
        })
        // Start the Mobile Remote command runtime and share the already-connected media client so
        // media commands reuse the same MediaSession (no duplicate connection).
        RemoteRuntime.ensureStarted(this)
        RemoteRuntime.attachMediaClient(mediaPlayback)
        // Rotation and process recreation return to the same page and drill-down path instead of
        // dropping the user on Home. Unknown or legacy names (REMOTE, DEVICES) are mapped by
        // PhoneNav.parse, so an old saved state never crashes the restore. An explicit deep-link
        // target (see MainActivityScreens) wins over the saved one: it is a fresh, deliberate
        // request from outside, not process-death restoration.
        val openScreen = intent.getStringExtra(MainActivityScreens.EXTRA_OPEN_SCREEN)?.let(PhoneNav::parse)
        val restoredScreen = openScreen ?: PhoneNav.parse(savedInstanceState?.getString(STATE_SCREEN))
        backStack = PhoneNav.BackStack(
            savedInstanceState?.getStringArrayList(STATE_BACK_STACK).orEmpty().map(PhoneNav::parse)
        )
        appsFavoritesOnly = savedInstanceState?.getBoolean(STATE_APPS_FAVORITES, true) ?: true
        appSearchQuery = savedInstanceState?.getString(STATE_APPS_QUERY).orEmpty()
        // Before the content: a recreated activity keeps its window, so a page that adds its own Back
        // (Appearance's sub-pages) attaches at once and has to land on top of this one.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!goBack()) { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
            }
        })
        setContentView(buildUi(restoredScreen))
        dev.autobridge.ui.PhoneMotion.revealLook(this)
        applySystemBarColors()
        refreshStatus()
    }

    /**
     * Reused-instance half of [MainActivityScreens]: when MainActivity is still in the back stack
     * (brought forward instead of recreated), onCreate does not run again, so the deep-link target
     * is applied here instead.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(MainActivityScreens.EXTRA_OPEN_SCREEN)?.let { showPhoneScreen(PhoneNav.parse(it)) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SCREEN, currentScreen.name)
        outState.putStringArrayList(STATE_BACK_STACK, ArrayList(backStack.entries.map { it.name }))
        outState.putBoolean(STATE_APPS_FAVORITES, appsFavoritesOnly)
        outState.putString(STATE_APPS_QUERY, appSearchQuery)
    }

    /**
     * One step back through the phone shell (header ‹ and the system Back both land here).
     * Returns false when there is nowhere left to go, so the system can leave the app.
     */
    private fun goBack(): Boolean {
        val target = backStack.back(currentScreen) ?: return false
        showPhoneScreen(target, fromBack = true)
        return true
    }

    /** Update, What's-new and Send-log flows; see [PhoneMaintenance]. */
    private val maintenance by lazy {
        PhoneMaintenance(this, openUrl = ::openExternalUrl, fallbackShare = ::shareDiagnostics)
    }

    /**
     * The Home microphone's transcript handler ([dev.autobridge.voice.PhoneVoiceSession]). Its
     * commands land on the same entry points the screens use: the browser, Home, Back, and the
     * Agent parser for anything outside the voice grammar.
     */
    private val voiceSession by lazy {
        dev.autobridge.voice.PhoneVoiceSession(this, object : dev.autobridge.voice.PhoneVoiceSession.Actions {
            override fun openUrl(url: String) {
                startActivity(browserScreenIntent().setData(android.net.Uri.parse(url)))
            }
            override fun openBrowser() = openBrowserOnCar()
            override fun goHome() = showPhoneScreen(PhoneScreen.HOME)
            override fun goBack() { this@MainActivity.goBack() }
            override fun openSection(section: dev.autobridge.library.HomeSection) = openHomeSection(section)
            override fun runAgentCommand(text: String) = runPhoneVoiceCommand(text)
        })
    }

    override fun onResume() {
        super.onResume()
        statusHandler.removeCallbacks(refreshStatusRunnable)
        refreshStatusRunnable.run()
        // Back from connecting the ADB helper or granting a permission: its switches follow that.
        if (currentScreen == PhoneScreen.MIRROR_SETTINGS) statusHandler.post(refreshMirrorSettings)
        maintenance.runPostUpdateChecks()
        // Sound effects on other apps need their service; it can only start while a screen is up.
        dev.autobridge.media.AudioEffectsService.sync(this)
    }

    /** Redraws the mirror settings in place, unless the page was left in the meantime. */
    private val refreshMirrorSettings = Runnable {
        if (currentScreen == PhoneScreen.MIRROR_SETTINGS) showPhoneScreen(PhoneScreen.MIRROR_SETTINGS, force = true)
    }

    private var floatingMap: dev.autobridge.navigation.route.FloatingMapView? = null

    override fun onStart() {
        super.onStart()
        floatingMap = dev.autobridge.navigation.route.FloatingMapView.attach(this)
    }

    override fun onPause() {
        statusHandler.removeCallbacks(refreshStatusRunnable)
        super.onPause()
    }

    override fun onStop() {
        // A transcript dialog does not outlive the screen.
        voiceSession.stop()
        dev.autobridge.navigation.route.FloatingMapView.detach(floatingMap)
        floatingMap = null
        super.onStop()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        homeMiniPlayer?.stop()
        mediaPlayback.disconnect()
        super.onDestroy()
    }

    /**
     * The system bars follow the Appearance palette: dark icons over a light theme, light over a
     * dark one. On Android 15+ the window is edge to edge and the shell's root shows through the
     * bars, which is why [buildUi] paints it with the palette's background; older versions take
     * the bar colours here.
     */
    @Suppress("DEPRECATION")
    private fun applySystemBarColors() {
        val palette = dev.autobridge.design.ThemeHolder.palette
        // The theme's own window colour is one shade for every preset; this is the page's.
        window.decorView.setBackgroundColor(palette.background)
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = palette.isLight
            isAppearanceLightNavigationBars = palette.isLight
        }
        if (android.os.Build.VERSION.SDK_INT < 35) {
            window.statusBarColor = palette.background
            window.navigationBarColor = palette.background
        }
    }

    private fun buildUi(initial: PhoneScreen = PhoneScreen.HOME): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(dev.autobridge.ui.AutoBridgeDesign.INK)
        }

        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            // The keyboard is part of the bottom inset: with edge-to-edge the window no longer
            // resizes for it, so Home's search field and every other input sat under the keyboard.
            val ime = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }
        // No bottom tab bar: Home is the hub and every other destination is a child reached from
        // it, directly or through Settings (see PhoneNav).
        screenContainer = FrameLayout(this).apply {
            setBackgroundColor(dev.autobridge.ui.AutoBridgeDesign.INK)
        }
        root.addView(
            screenContainer,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        showPhoneScreen(initial, fromBack = true)
        return root
    }

    private fun showPhoneScreen(requested: PhoneScreen, force: Boolean = false, fromBack: Boolean = false) {
        val target = if (requested == PhoneScreen.PROFILE && selectedApp == null) {
            PhoneScreen.APPS
        } else {
            requested
        }
        // Re-selecting the destination already on screen is a no-op rather than a rebuild: tapping
        // the active bottom-bar tab used to discard the Applications search term and the scroll
        // position and hand back an identical screen. PROFILE is exempt because which app it shows
        // is state, so the same destination can still need a rebuild. [force] overrides this for
        // callers that need the same screen rebuilt with new data (e.g. the weather chip landing).
        if (!force && screenRendered && target == currentScreen && target != PhoneScreen.PROFILE) return
        if (!fromBack) backStack.onNavigate(if (screenRendered) currentScreen else null, target)
        val moved = screenRendered && target != currentScreen
        screenRendered = true
        currentScreen = target
        debugStateView = null
        developerLogView = null
        developerMirrorEventsView = null
        labSummaryView = null
        screenContainer.removeAllViews()

        val screen = when (target) {
            PhoneScreen.HOME -> buildHomeScreen()
            PhoneScreen.SETTINGS -> buildSettingsMenu()
            // Any change recreates the activity: tokens, Compose schemes and the font scale are all
            // read while a screen is built, and the saved route brings the user back here.
            PhoneScreen.APPEARANCE -> dev.autobridge.ui.AppearanceScreen.build(this, onBack = { goBack() }) {
                dev.autobridge.ui.PhoneMotion.rememberLook(this)
                recreate()
            }
            PhoneScreen.CONTROL -> buildControlScreen()
            PhoneScreen.CONTROL_HISTORY -> buildCommandHistoryScreen()
            PhoneScreen.APPS -> buildAppsScreen()
            PhoneScreen.PROFILE -> buildProfileScreen()
            PhoneScreen.MIRROR_SETTINGS -> buildMirrorSettingsScreen()
            PhoneScreen.INPUT_TOUCH -> buildInputTouchScreen()
            PhoneScreen.ADVANCED -> buildAdvancedScreen()
            PhoneScreen.DEVELOPER -> buildDeveloperScreen()
            PhoneScreen.CAR_CONNECTION -> buildCarConnectionScreen()
            PhoneScreen.AGENT_COMMANDS -> buildAgentCommandsScreen()
            PhoneScreen.ABOUT -> buildAboutScreen()
            // Two-column cards rather than a long list: More is a handful of places to go, each
            // with its own colour, so they read as destinations instead of settings rows.
            PhoneScreen.HOME_MORE -> buildHomeGroupScreen(
                getString(R.string.home_tile_more),
                getString(R.string.home_more_subtitle),
                dev.autobridge.ui.PhoneHomeLayout.moreSections,
                grid = true
            )
        }
        screenContainer.addView(
            screen,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        // Only a change of place moves: the same page rebuilt with new data appears where it was.
        if (moved) dev.autobridge.ui.PhoneMotion.sharedAxis(screen, forward = !fromBack)

        refreshStatus()
    }

    /**
     * Home: a launcher/dashboard rather than a grid of every feature. Android Auto status, Send
     * to Car with its recent sends, then six Quick Launch tiles ([dev.autobridge.ui.PhoneHomeLayout]). Every
     * section the old grid showed is still reachable: directly, through Music / TV / Radio, or
     * behind More. The car's own grid is unchanged.
     */
    private fun buildHomeScreen(): View {
        maybeCheckUpdateFromHome()
        val layout = dev.autobridge.ui.PhoneHomeLayout
        val design = dev.autobridge.ui.AutoBridgeDesign
        val tiles = dev.autobridge.ui.PhoneHomeLayout.Tile.entries.map { tile ->
            when (tile) {
                dev.autobridge.ui.PhoneHomeLayout.Tile.BROWSER, dev.autobridge.ui.PhoneHomeLayout.Tile.YOUTUBE,
                dev.autobridge.ui.PhoneHomeLayout.Tile.RADIO, dev.autobridge.ui.PhoneHomeLayout.Tile.TV -> {
                    val section = layout.directSection.getValue(tile)
                    dev.autobridge.ui.HomeTileUi(getString(tile.titleRes), section.iconRes, section.accent) { openHomeSection(section) }
                }
                // Music opens the Library screen directly, with its chip row pre-selected, instead
                // of the old chooser page — Library itself is the chooser now (phase 3). Favorite
                // apps stay reachable from Settings > Apps & profiles.
                dev.autobridge.ui.PhoneHomeLayout.Tile.MUSIC -> dev.autobridge.ui.HomeTileUi(
                    getString(tile.titleRes), R.drawable.ic_browser_music, design.ACCENT_FILES
                ) {
                    startActivity(
                        dev.autobridge.library.LibraryActivity.intent(
                            this, dev.autobridge.library.LibraryActivity.Section.MUSIC
                        )
                    )
                }
                dev.autobridge.ui.PhoneHomeLayout.Tile.MORE -> dev.autobridge.ui.HomeTileUi(
                    getString(tile.titleRes), R.drawable.ic_browser_more, design.ACCENT_SYSTEM
                ) { showPhoneScreen(PhoneScreen.HOME_MORE) }
            }
        }

        val dashboard = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                AutoBridgePhoneTheme {
                    dev.autobridge.ui.HomeDashboard(
                        tiles = tiles,
                        onOpenConnection = { showPhoneScreen(PhoneScreen.CAR_CONNECTION) },
                        onOpenAndroidAuto = { startActivity(dev.autobridge.mirror.MirrorSetupActivity.intent(this@MainActivity)) },
                        onEditQuickLaunch = { appsFavoritesOnly = true; showPhoneScreen(PhoneScreen.APPS) },
                        onOpenController = { showPhoneScreen(PhoneScreen.CONTROL) },
                        onMirror = { requestScreenCapture() },
                        onBridgeDuo = duoScreenIntent()?.let { intent -> { startActivity(intent) } },
                        onOpenMap = { openHomeSection(dev.autobridge.library.HomeSection.MAP) },
                        onOpenGauges = { openHomeSection(dev.autobridge.library.HomeSection.GAUGES) },
                        onStreaming = {
                            startActivity(dev.autobridge.library.LibraryActivity.intent(this@MainActivity, dev.autobridge.library.LibraryActivity.Section.STREAMING))
                        },
                        onDisplaySettings = { showPhoneScreen(PhoneScreen.MIRROR_SETTINGS) },
                        onAdbHelper = adbHelperIntent()?.let { intent -> { startActivity(intent) } },
                        updateVersion = homeUpdate?.release?.versionName,
                        onOpenUpdate = { homeUpdate?.let(::showUpdateDialog) },
                        onDismissUpdate = ::dismissHomeUpdate,
                        resumeRadio = homeRadio.value,
                        onOpenRadio = ::openHomeRadio,
                        onToggleRadio = ::toggleHomeRadio
                    )
                }
            }
        }
        val body = design.body(this).apply {
            addView(dashboard, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
            // Same rule as the About page: an off-store payment prompt is for the sideload flavors only.
            if (BuildConfig.AUTOBRIDGE_MODE != "SAFE") {
                addView(
                    design.pill(this@MainActivity, getString(R.string.home_donate), accent = design.ACCENT_FAVORITE) { showDonateChoices() },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(12)
                        gravity = android.view.Gravity.CENTER_HORIZONTAL
                    }
                )
            }
        }

        val bar = homeMiniPlayer ?: dev.autobridge.ui.MiniPlayer(this, mediaPlayback) {
            startActivity(
                dev.autobridge.library.PlayerActivity.intent(
                    context = this,
                    url = "",
                    title = mediaPlayback.currentTitle.orEmpty(),
                    subtitle = mediaPlayback.currentArtist.orEmpty(),
                    video = false
                )
            )
        }.also { homeMiniPlayer = it; it.start() }
        // Radio on the session is shown by the radio card, live: the bar would say it twice.
        bar.hideWhen = { radioOnSession() != null }
        bar.onTick = ::refreshHomeRadio
        // History may have moved since the last build (a station played elsewhere): read it again.
        lastRadioRead = false
        radioLookupUrl = null
        refreshHomeRadio()
        (bar.view.parent as? ViewGroup)?.removeView(bar.view)
        val bottom = LinearLayout(this).apply {
            setPadding(dp(16), 0, dp(16), dp(10))
            addView(bar.view, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        return design.page(
            context = this,
            header = design.header(
                context = this,
                title = getString(R.string.app_name),
                // One line: the room goes to what is used in the car. The version is on About.
                logo = R.mipmap.ic_launcher_round,
                compact = true,
                // Outdoor temperature when a Weather place is saved; the connection itself is
                // the status card right below, so the chip no longer repeats it.
                chip = homeStatusChip(),
                actions = listOf(
                    dev.autobridge.ui.AutoBridgeDesign.HeaderAction("\uD83C\uDF99", ::homeVoiceSearch, filled = true),
                    // Home is the hub now that the bottom tab bar is gone, so this is the only way
                    // into Settings from here.
                    dev.autobridge.ui.AutoBridgeDesign.HeaderAction("\u2699", { showPhoneScreen(PhoneScreen.SETTINGS) })
                )
            ),
            body = body,
            bottomBar = bottom,
            applyInsets = false
        )
    }

    /** What the break-reminder row says: off, or how often. */
    private fun breakReminderCaption(): String {
        val hours = dev.autobridge.breakreminder.BreakReminder.hours(this)
        return if (hours == 0) getString(R.string.break_reminder_off) else resources.getQuantityString(R.plurals.break_reminder_every, hours, hours)
    }

    /**
     * Off, or every 1 to 4 hours of driving with the car connected: a sheet of choices, as in the
     * design. (The AlertDialog it replaces set a message, which made Android drop the choice list.)
     */
    private fun showBreakReminderChoice() {
        val options = dev.autobridge.breakreminder.BreakReminderOptions.HOURS
        val labels = listOf(getString(R.string.break_reminder_off)) +
            options.map { resources.getQuantityString(R.plurals.break_reminder_every, it, it) }
        val current = dev.autobridge.breakreminder.BreakReminder.hours(this)
        val form = dev.autobridge.ui.CarToolForm(this, getString(R.string.break_reminder_title), getString(R.string.break_reminder_subtitle))
        form.choices(labels, if (current == 0) 0 else options.indexOf(current) + 1) { which ->
            dev.autobridge.breakreminder.BreakReminder.setHours(this, if (which == 0) 0 else options[which - 1])
            // My Car re-reads its tiles on resume; a dialog does not pause the page.
            showPhoneScreen(currentScreen, force = true)
        }
        form.note(getString(R.string.break_reminder_takes_effect))
        form.showChoices()
    }

    /** The coffee button on Home: the same support card as the About page, in a dialog. */
    private fun showDonateChoices() {
        val content = ScrollView(this).apply {
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(supportCard(framed = true))
        }
        android.app.AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setView(content)
            .setPositiveButton(getString(R.string.about_promptpay_close), null)
            .show()
    }

    /** The phone's support card (see [dev.autobridge.ui.SupportCard]); links open in a Custom Tab. */
    private fun supportCard(framed: Boolean): View = dev.autobridge.ui.SupportCard.view(
        context = this,
        channels = dev.autobridge.support.SupportChannels.available(safeBuild = BuildConfig.AUTOBRIDGE_MODE == "SAFE"),
        framed = framed
    ) { url -> openInAppUrl(url) }

    /** Home > Music / TV / Radio / More: a short list of the sections grouped behind one tile. */
    private fun buildHomeGroupScreen(
        title: String,
        subtitle: String,
        sections: List<dev.autobridge.library.HomeSection>,
        grid: Boolean = false
    ): View =
        dev.autobridge.ui.PhoneLauncherUi.screen(
            context = this,
            title = title,
            subtitle = subtitle,
            entries = sections.map { section ->
                dev.autobridge.ui.PhoneLauncherUi.Entry(
                    title = section.title(this),
                    icon = section.iconRes,
                    caption = section.caption(this),
                    accent = section.accent,
                    open = { openHomeSection(section) }
                )
            },
            grid = grid,
            home = { goBack() },
            applyInsets = false
        )

    /**
     * The radio station the media session is on, when it is one (not a TV channel, not a song).
     * Asked every second by the tick, so the history lookup is redone only when the item changes.
     */
    private fun radioOnSession(): dev.autobridge.iptv.IptvHistoryStore.Item? {
        if (!::mediaPlayback.isInitialized || !mediaPlayback.isConnected || mediaPlayback.hasVideo) return null
        val url = mediaPlayback.currentUri?.takeIf { it.isNotBlank() } ?: return null
        if (url != radioLookupUrl) {
            radioLookupUrl = url
            lastRadioRead = false
            radioLookup = dev.autobridge.iptv.IptvHistoryStore.recent(this, dev.autobridge.iptv.IptvKind.RADIO)
                .firstOrNull { it.url == url }
        }
        return radioLookup
    }

    private var radioLookupUrl: String? = null
    private var radioLookup: dev.autobridge.iptv.IptvHistoryStore.Item? = null

    /** The station played last; read once per Home build, not once per tick. */
    private fun lastRadio(): dev.autobridge.iptv.IptvHistoryStore.Item? {
        if (!lastRadioRead) {
            lastRadioRead = true
            lastRadioItem = dev.autobridge.iptv.IptvHistoryStore.recent(this, dev.autobridge.iptv.IptvKind.RADIO)
                .firstOrNull { it.url.isNotBlank() }
        }
        return lastRadioItem
    }

    private var lastRadioRead = false
    private var lastRadioItem: dev.autobridge.iptv.IptvHistoryStore.Item? = null

    /**
     * Home's radio card: the station on the air, live, when the session is on one; otherwise the
     * station played last, one tap from playing again. Null when no station was ever played.
     */
    private fun refreshHomeRadio() {
        val live = radioOnSession()
        val last = live ?: lastRadio()
        val next = last?.let { item ->
            val now = live?.let {
                dev.autobridge.radio.RadioNowPlaying.of(mediaPlayback.currentItemTitle, mediaPlayback.currentTitle, mediaPlayback.currentArtist)
            }
            val logoAddress = (if (live != null) mediaPlayback.currentArtworkUri else null) ?: item.logo
            dev.autobridge.ui.ResumeRadioUi(
                station = now?.station?.takeIf { it.isNotBlank() } ?: item.title,
                logo = logoAddress.takeIf { it.isNotBlank() }?.let { address ->
                    dev.autobridge.ui.ImageLoader.bitmap(this, address) { refreshHomeRadio() }
                },
                live = live != null,
                playing = live != null && mediaPlayback.isPlayRequested,
                song = now?.song?.let { song -> listOfNotNull(song, now.artist).joinToString(" · ") }
            )
        }
        if (homeRadio.value != next) homeRadio.value = next
    }

    /** The card itself: the player for the station on the air, or the last station played again. */
    private fun openHomeRadio() {
        if (radioOnSession() == null) playLastRadio()
        startActivity(dev.autobridge.library.RadioPlayerActivity.intent(this))
    }

    /** The card's round button: pause or resume the station on the air, else play the last one. */
    private fun toggleHomeRadio() {
        if (radioOnSession() == null) {
            playLastRadio()
        } else if (mediaPlayback.isPlayRequested) {
            mediaPlayback.pause()
        } else {
            mediaPlayback.resume()
        }
        refreshHomeRadio()
    }

    /** Plays the last station with the recent stations as the queue, so next/previous still step. */
    private fun playLastRadio() {
        val recent = dev.autobridge.iptv.IptvHistoryStore.recent(this, dev.autobridge.iptv.IptvKind.RADIO)
        val last = recent.firstOrNull { it.url.isNotBlank() } ?: return
        val station = dev.autobridge.radio.RadioRepository.RadioHistory.toRadioStation(last)
        dev.autobridge.radio.RadioRepository.recordPlayback(this, station)
        dev.autobridge.radio.RadioRepository.playFromItems(station, recent, last)
    }

    private fun openHomeSection(section: dev.autobridge.library.HomeSection) {
        val librarySection = section.librarySection
        val url = section.webUrl
        when {
            librarySection != null ->
                startActivity(dev.autobridge.library.LibraryActivity.intent(this, librarySection))
            url != null -> startActivity(browserScreenIntent().setData(android.net.Uri.parse(url)))
            section == dev.autobridge.library.HomeSection.WEB -> openBrowserOnCar()
            section == dev.autobridge.library.HomeSection.MAP ->
                startActivity(dev.autobridge.navigation.route.NativeNavigationActivity.openMap(this))
            section == dev.autobridge.library.HomeSection.GAUGES ->
                startActivity(dev.autobridge.obd.ObdGaugesActivity.intent(this))
            section == dev.autobridge.library.HomeSection.WEATHER ->
                startActivity(dev.autobridge.weather.WeatherActivity.intent(this))
            section == dev.autobridge.library.HomeSection.MIRROR -> requestScreenCapture()
            section == dev.autobridge.library.HomeSection.APPS -> showPhoneScreen(PhoneScreen.APPS)
            section == dev.autobridge.library.HomeSection.REMOTE -> showPhoneScreen(PhoneScreen.CONTROL)
            else -> showPhoneScreen(PhoneScreen.SETTINGS)
        }
    }

    /**
     * Outdoor temperature for the user's saved Weather place when available, otherwise connection
     * + vehicle state — kept to a couple of short words so the chip never wraps. Reads only the
     * [dev.autobridge.weather.WeatherRepository] cache; [refreshHomeWeatherIfNeeded] is what kicks
     * off (and redraws Home after) an actual fetch.
     */
    private fun homeStatusChip(): String? {
        refreshHomeWeatherIfNeeded()
        val place = dev.autobridge.weather.WeatherLocationStore.place(this)
        val snapshot = dev.autobridge.weather.WeatherRepository.cachedSnapshot()
        if (place != null && snapshot != null && snapshot.place == place) {
            return "${Math.round(snapshot.temperatureC)}°C"
        }
        // No weather: no chip. Connection state is the Android Auto card under the header.
        return null
    }

    private var homeWeatherRequested = false

    /**
     * Fires one Weather fetch per Home visit when a place is saved and nothing has loaded yet,
     * then redraws Home so the chip picks up the result. Guarded by [homeWeatherRequested] so a
     * screen full of chip reads does not queue a request per rebuild.
     */
    private fun refreshHomeWeatherIfNeeded() {
        if (homeWeatherRequested) return
        val place = dev.autobridge.weather.WeatherLocationStore.place(this) ?: return
        val cached = dev.autobridge.weather.WeatherRepository.cachedSnapshot()
        if (cached != null && cached.place == place) return
        homeWeatherRequested = true
        dev.autobridge.weather.WeatherRepository.load(this, forceRefresh = false) {
            homeWeatherRequested = false
            if (currentScreen == PhoneScreen.HOME) showPhoneScreen(PhoneScreen.HOME, force = true)
        }
    }

    /**
     * Header microphone: dictate a command or search. The phone's own speech service listens and
     * the phrase goes to [voiceSession], which parses it with
     * [dev.autobridge.voice.VoiceCommandParser]. Falls back to the browser's own
     * search entry when the device has no speech recognizer.
     */
    private fun homeVoiceSearch() {
        val intent = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(
                android.speech.RecognizerIntent.EXTRA_PROMPT,
                getString(R.string.voice_prompt_say_command)
            )
        }
        val started = runCatching { startActivityForResult(intent, REQUEST_VOICE_SEARCH) }.isSuccess
        if (!started) {
            Toast.makeText(this, getString(R.string.voice_no_recognizer), Toast.LENGTH_SHORT)
                .show()
            openBrowserOnCar()
        }
    }

    /**
     * Runs a dictated phrase through the same parser the car Agent uses, then maps each action
     * onto the phone's own entry points (the car router needs a car Screen, so it is not reused
     * here). Anything that is not a recognised command still ends up as a browser search.
     */
    private fun runPhoneVoiceCommand(spoken: String) {
        val command = dev.autobridge.agent.AgentCommandRouter.parse(spoken) ?: return
        val action = command.action
        fun openUrl(url: String) =
            startActivity(browserScreenIntent().setData(android.net.Uri.parse(url)))
        fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        when (action) {
            dev.autobridge.agent.AgentCommandRouter.AgentAction.OPEN_URL -> {
                val url = dev.autobridge.entertainment.ContentAddress.https(command.argument.orEmpty())
                if (url != null) openUrl(url)
                else openUrl(dev.autobridge.entertainment.ContentAddress.webSearch(spoken))
            }
            dev.autobridge.agent.AgentCommandRouter.AgentAction.OPEN_BROWSER,
            dev.autobridge.agent.AgentCommandRouter.AgentAction.ENTER_FULLSCREEN,
            dev.autobridge.agent.AgentCommandRouter.AgentAction.EXIT_FULLSCREEN -> openBrowserOnCar()
            dev.autobridge.agent.AgentCommandRouter.AgentAction.OPEN_MIRROR -> requestScreenCapture()
            dev.autobridge.agent.AgentCommandRouter.AgentAction.OPEN_MEDIA ->
                startActivity(
                    dev.autobridge.library.LibraryActivity.intent(
                        this, dev.autobridge.library.LibraryActivity.Section.PLAYLISTS
                    )
                )
            dev.autobridge.agent.AgentCommandRouter.AgentAction.RESUME_MEDIA -> {
                mediaPlayback.resume()
                toast(getString(R.string.agent_toast_resuming_playback))
            }
            dev.autobridge.agent.AgentCommandRouter.AgentAction.LOG_FUEL ->
                toast(dev.autobridge.fuel.FuelVoiceLogger.log(this, command.argument.orEmpty()).message)
            dev.autobridge.agent.AgentCommandRouter.AgentAction.OPEN_RECENT ->
                toast(getString(R.string.car_agent_recent_on_car))
            dev.autobridge.agent.AgentCommandRouter.AgentAction.ENABLE_DESKTOP -> {
                dev.autobridge.browser.BrowserUserAgentStore.select(
                    this, dev.autobridge.browser.BrowserUserAgentMode.DESKTOP
                )
                toast(getString(R.string.agent_toast_desktop_on))
            }
            dev.autobridge.agent.AgentCommandRouter.AgentAction.DISABLE_DESKTOP -> {
                dev.autobridge.browser.BrowserUserAgentStore.select(
                    this, dev.autobridge.browser.BrowserUserAgentMode.MOBILE
                )
                toast(getString(R.string.agent_toast_desktop_off))
            }
        }
    }

    /**
     * Opens the language choice.
     *
     * Android 13+ has a per-app language screen of its own, populated from
     * `res/xml/locales_config.xml`, and that is where users look for it — it also scales to any
     * number of languages for free. Below that the platform offers nothing, so the row cycles
     * [AppLocale.OPTIONS] in place and restarts the shell to redraw it, which is the same
     * tap-to-cycle shape the rest of these settings use.
     */
    private fun chooseLanguage() {
        if (AppLocale.openSystemPicker(this)) return
        val next = AppLocale.nextOption(this)
        if (AppLocale.select(this, next.tag)) recreate() else showPhoneScreen(PhoneScreen.SETTINGS)
    }

    /** One titled group of rows on a settings-style list page. */
    private class SettingsGroup(
        val label: String,
        val rows: List<SettingsRow> = emptyList(),
        /** Pre-built views that render inside the group card after [rows]; e.g. the Safety switch. */
        val customRows: List<View> = emptyList()
    )

    /**
     * One row on a settings list. [value], when set, draws the row as a value row (icon badge, the
     * value right-aligned); otherwise it is a normal row with a caption under the title.
     */
    private class SettingsRow(
        val title: String,
        val caption: String,
        val icon: Int,
        val accent: Int,
        val value: String? = null,
        val open: () -> Unit
    )

    private fun settingsEntry(
        title: String,
        caption: String,
        icon: Int,
        accent: Int = dev.autobridge.ui.AutoBridgeDesign.ACCENT_SYSTEM,
        action: () -> Unit
    ) = SettingsRow(
        title = title,
        caption = caption,
        icon = icon,
        accent = accent,
        open = action
    )

    /**
     * A GENERAL-style row: icon badge, the current [value] shown right-aligned before the
     * chevron (design 07 "Agent & Commands → Quick actions, history", "Language → ไทย").
     */
    private fun settingsValueEntry(title: String, value: String, icon: Int, action: () -> Unit) = SettingsRow(
        title = title,
        caption = "",
        icon = icon,
        accent = dev.autobridge.ui.AutoBridgeDesign.ACCENT_SYSTEM,
        value = value,
        open = action
    )

    /**
     * A grouped list page in the launcher's visual language: header, then each group as a quiet
     * section label over one rounded card whose rows are divided by hairlines (design 07). [back]
     * is null for the Settings root tab.
     */
    private fun settingsListPage(
        title: String,
        subtitle: String?,
        groups: List<SettingsGroup>,
        back: (() -> Unit)?,
        searchHint: String? = null
    ): View {
        val design = dev.autobridge.ui.AutoBridgeDesign
        val body = design.body(this)
        // With a search hint the page gets a filter box on top: typing narrows every group to the
        // rows whose title or caption matches, so a setting can be found without knowing its group.
        val groupsHolder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (searchHint != null) {
            body.addView(
                design.searchField(this, searchHint, "") { query -> renderSettingsGroups(groupsHolder, groups, query) },
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) }
            )
        }
        body.addView(groupsHolder, LinearLayout.LayoutParams(-1, -2))
        renderSettingsGroups(groupsHolder, groups, "")
        return design.page(
            context = this,
            header = design.header(context = this, title = title, subtitle = subtitle, onBack = back),
            body = body,
            applyInsets = false
        )
    }

    /** Draws [groups] into [holder], keeping only rows that match [query] (all rows when blank). */
    private fun renderSettingsGroups(holder: LinearLayout, groups: List<SettingsGroup>, query: String) {
        val ui = dev.autobridge.ui.SettingsUi
        val needle = query.trim()
        holder.removeAllViews()
        val sections = mutableListOf<Pair<View, Int>>()
        groups.forEach { group ->
            val matching = if (needle.isEmpty()) group.rows else group.rows.filter {
                it.title.contains(needle, ignoreCase = true) || it.caption.contains(needle, ignoreCase = true) ||
                    group.label.contains(needle, ignoreCase = true)
            }
            // Custom rows are pre-built views with no searchable text; they show with the full list.
            val custom = if (needle.isEmpty()) group.customRows else emptyList()
            if (matching.isEmpty() && custom.isEmpty()) return@forEach
            custom.forEach { (it.parent as? ViewGroup)?.removeView(it) }
            val cardRows = buildList {
                matching.forEach { entry ->
                    add(
                        if (entry.value != null) ui.valueRow(
                            context = this@MainActivity,
                            title = entry.title,
                            value = entry.value,
                            icon = entry.icon,
                            accent = entry.accent,
                            onClick = entry.open
                        ) else ui.row(
                            context = this@MainActivity,
                            title = entry.title,
                            caption = entry.caption,
                            icon = entry.icon,
                            accent = entry.accent,
                            onClick = entry.open
                        )
                    )
                }
                addAll(custom)
            }
            sections += ui.group(this, group.label, cardRows) to cardRows.size
        }
        fun LinearLayout.addSection(view: View) =
            addView(view, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
        // A wide window reads the same groups in the same order, down one column and then the next.
        val split = dev.autobridge.ui.SettingsUi.columnBreak(sections.map { it.second })
        if (!dev.autobridge.ui.AutoBridgeDesign.isWide(this) || split == 0) {
            sections.forEach { holder.addSection(it.first) }
            return
        }
        holder.addView(LinearLayout(this).apply {
            listOf(sections.take(split), sections.drop(split)).forEachIndexed { index, part ->
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    part.forEach { addSection(it.first) }
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { if (index > 0) marginStart = dp(16) })
            }
        }, LinearLayout.LayoutParams(-1, -2))
    }

    /**
     * Settings root. Four groups matching design 07_PhoneSettings.png: CAR & APPS (connection,
     * duo screen, apps, display, input), PLAYBACK & WEB (video, youtube, browser), SAFETY (bypass
     * switch), GENERAL (agent, language, advanced, about).
     */
    private fun buildSettingsMenu(): View {
        val design = dev.autobridge.ui.AutoBridgeDesign
        val ui = dev.autobridge.ui.SettingsUi
        val bypassOn = dev.autobridge.safety.BypassPolicyStore.enabled
        // Safety bypass: an accent-tinted toggle on a card inside the SAFETY group (design 07).
        // The row toggles; turning ON still goes through the confirm dialog, turning OFF is
        // immediate — the exact behaviour (and persistent notification via toggleBypass) as before.
        val bypassRow = ui.switchRow(
            context = this,
            title = getString(R.string.bypass_setting_title),
            caption = getString(
                if (bypassOn) R.string.bypass_setting_summary_on
                else R.string.bypass_setting_summary_off
            ),
            icon = R.drawable.ic_menu_shield,
            accent = design.ACCENT_RADIO,
            checked = bypassOn,
            onToggle = {
                if (!dev.autobridge.safety.BypassPolicyStore.enabled) {
                    // Turning ON: show the same confirmation dialog as before.
                    android.app.AlertDialog.Builder(this@MainActivity, dev.autobridge.settings.ScreenAppearance.dialogTheme())
                        .setTitle(R.string.bypass_confirm_title)
                        .setMessage(R.string.bypass_confirm_message)
                        .setNegativeButton(R.string.action_cancel) { _, _ ->
                            // Nothing changed; rebuild so the toggle reflects the still-off state.
                            showPhoneScreen(PhoneScreen.SETTINGS, force = true)
                        }
                        .setOnCancelListener {
                            showPhoneScreen(PhoneScreen.SETTINGS, force = true)
                        }
                        .setPositiveButton(R.string.bypass_notification_action_turn_on) { _, _ -> toggleBypass() }
                        .show()
                } else {
                    // Turning OFF: disable immediately.
                    toggleBypass()
                }
            }
        )

        return settingsListPage(
            title = getString(R.string.settings_title),
            subtitle = null,
            back = { goBack() },
            searchHint = getString(R.string.settings_search_hint),
            groups = listOf(
                SettingsGroup(getString(R.string.settings_group_car_apps), buildList {
                    add(settingsEntry(
                        getString(R.string.settings_car_connection),
                        getString(R.string.settings_car_connection_caption),
                        R.drawable.ic_tile_car,
                        accent = design.ACCENT
                    ) {
                        showPhoneScreen(PhoneScreen.CAR_CONNECTION)
                    })
                    addAll(projectionSetupEntry())
                    add(settingsEntry(
                        getString(R.string.obd_title),
                        getString(R.string.obd_settings_caption),
                        R.drawable.ic_tile_gauge,
                        accent = design.ACCENT
                    ) {
                        startActivity(dev.autobridge.obd.ObdGaugesActivity.intent(this@MainActivity))
                    })
                    add(settingsEntry(
                        getString(R.string.settings_app_profiles),
                        getString(R.string.settings_app_profiles_caption_full),
                        R.drawable.ic_tile_apps,
                        accent = design.ACCENT_SYSTEM
                    ) {
                        appsFavoritesOnly = true
                        showPhoneScreen(PhoneScreen.APPS)
                    })
                }),
                // Everything about what the car screen shows and how it is driven, in one place:
                // these used to sit in the Car & apps group among the connection rows.
                SettingsGroup(getString(R.string.settings_group_display), buildList {
                    add(settingsEntry(
                        getString(R.string.settings_display_mirror),
                        getString(R.string.settings_display_mirror_caption),
                        R.drawable.ic_tile_mirror,
                        accent = design.ACCENT
                    ) {
                        showPhoneScreen(PhoneScreen.MIRROR_SETTINGS)
                    })
                    add(settingsEntry(
                        getString(R.string.settings_input_touch),
                        getString(R.string.settings_input_touch_caption),
                        R.drawable.ic_tile_touch,
                        accent = design.ACCENT
                    ) {
                        showPhoneScreen(PhoneScreen.INPUT_TOUCH)
                    })
                    addAll(duoScreenEntry())
                    add(settingsEntry(
                        getString(R.string.nav_settings_title),
                        getString(R.string.nav_settings_caption),
                        R.drawable.ic_menu_navigation,
                        accent = design.ACCENT
                    ) {
                        startActivity(dev.autobridge.navigation.NavigationSettingsActivity.intent(this@MainActivity))
                    })
                    add(settingsEntry(
                        getString(R.string.route_title),
                        getString(R.string.route_settings_caption),
                        R.drawable.ic_menu_navigation,
                        accent = design.ACCENT
                    ) {
                        // The map itself once either part is on; until then, the settings that turn them on.
                        val route = dev.autobridge.navigation.route.RouteSettings.current()
                        startActivity(
                            if (route.mapEnabled || route.routingEnabled) dev.autobridge.navigation.route.NavigationMapActivity.intent(this@MainActivity)
                            else dev.autobridge.navigation.route.NativeNavigationActivity.intent(this@MainActivity)
                        )
                    })
                    add(settingsEntry(
                        getString(R.string.board_title),
                        getString(R.string.board_caption),
                        R.drawable.ic_tile_apps,
                        accent = design.ACCENT
                    ) {
                        startActivity(dev.autobridge.board.WidgetBoardActivity.intent(this@MainActivity))
                    })
                    addAll(desktopBrowserEntry())
                }),
                SettingsGroup(getString(R.string.settings_group_playback_web), listOf(
                    settingsEntry(
                        getString(R.string.settings_video),
                        getString(R.string.settings_video_caption_full),
                        R.drawable.ic_menu_movie,
                        accent = design.ACCENT_VIDEO
                    ) {
                        startActivity(dev.autobridge.library.VideoSettingsActivity.intent(this))
                    },
                    settingsEntry(
                        getString(R.string.settings_sound_effects),
                        getString(R.string.settings_sound_effects_caption),
                        R.drawable.ic_tile_sound,
                        accent = design.ACCENT_RADIO
                    ) {
                        dev.autobridge.library.AudioEffectsSheet(this).show()
                    },
                    settingsEntry(
                        getString(R.string.settings_youtube),
                        getString(R.string.settings_youtube_caption_full),
                        R.drawable.ic_tile_youtube,
                        accent = design.ACCENT_FAVORITE
                    ) {
                        startActivity(dev.autobridge.youtube.YouTubeSettingsActivity.intent(this))
                    },
                    settingsEntry(
                        getString(R.string.settings_browser),
                        getString(R.string.settings_browser_caption),
                        R.drawable.ic_tile_web,
                        accent = design.ACCENT_WEB
                    ) {
                        openBrowserSettings()
                    }
                )),
                SettingsGroup(
                    label = getString(R.string.settings_group_safety),
                    customRows = listOf(bypassRow)
                ),
                SettingsGroup(getString(R.string.settings_group_general), listOf(
                    settingsEntry(
                        getString(R.string.agent_screen_title),
                        getString(R.string.agent_screen_subtitle),
                        R.drawable.ic_browser_agent
                    ) {
                        showPhoneScreen(PhoneScreen.AGENT_COMMANDS)
                    },
                    settingsEntry(
                        getString(R.string.voice_settings_title),
                        getString(R.string.voice_settings_caption_system),
                        R.drawable.ic_car_mic
                    ) {
                        startActivity(dev.autobridge.voice.VoiceSettingsActivity.intent(this))
                    },
                    settingsValueEntry(
                        getString(R.string.appearance_title),
                        dev.autobridge.ui.AppearanceScreen.summary(this),
                        R.drawable.ic_menu_palette
                    ) { showPhoneScreen(PhoneScreen.APPEARANCE) },
                    settingsValueEntry(
                        getString(R.string.settings_language),
                        getString(AppLocale.selectedOption(this).labelRes),
                        R.drawable.ic_menu_translate
                    ) { chooseLanguage() },
                    settingsEntry(
                        getString(R.string.settings_advanced),
                        getString(R.string.settings_advanced_caption),
                        R.drawable.ic_action_controls
                    ) {
                        showPhoneScreen(PhoneScreen.ADVANCED)
                    },
                    settingsEntry(
                        getString(R.string.settings_send_log),
                        getString(R.string.settings_send_log_caption),
                        R.drawable.ic_menu_send
                    ) { maintenance.sendLogReport() },
                    settingsEntry(
                        getString(R.string.settings_about),
                        getString(R.string.settings_about_caption),
                        R.drawable.ic_browser_info
                    ) {
                        showPhoneScreen(PhoneScreen.ABOUT)
                    }
                ))
            )
        )
    }

    /**
     * The Duo Screen row, present only in the sideload flavors that actually ship the feature.
     *
     * Resolved by component name rather than referenced directly: the activity and its strings live
     * in a flavor-specific source set, so the safe (Play) build has neither, and a direct reference
     * would not compile there. Uses explicit string resources from the shared strings.xml so the
     * text matches the design.
     */
    private fun duoScreenEntry(): List<SettingsRow> {
        val intent = duoScreenIntent() ?: return emptyList()
        return listOf(
            settingsEntry(
                getString(R.string.settings_duo_screen),
                getString(R.string.settings_duo_screen_caption),
                R.drawable.ic_browser_split,
                accent = dev.autobridge.ui.AutoBridgeDesign.ACCENT_SYSTEM
            ) { startActivity(intent) }
        )
    }

    /**
     * Bridge Web / Bridge Mirror on Android Auto: re-running the install-source step after an
     * update, and listing or unlisting Bridge Mirror. Resolved by name like [duoScreenIntent], and
     * absent from the safe build, which has no projection route.
     */
    private fun projectionSetupEntry(): List<SettingsRow> {
        val intent = Intent().setClassName(this, "dev.autobridge.projection.ProjectionSetupActivity")
            .takeIf { packageManager.resolveActivity(it, 0) != null } ?: return emptyList()
        return listOf(
            settingsEntry(
                getString(R.string.settings_projection_setup),
                getString(R.string.settings_projection_setup_caption),
                R.drawable.ic_menu_car_entry,
                accent = dev.autobridge.ui.AutoBridgeDesign.ACCENT_SYSTEM
            ) { startActivity(intent) }
        )
    }

    /**
     * Settings > Desktop Browser Engine (Linux Chrome / Brave). Resolved by name like
     * [duoScreenIntent]: the screen and its engine exist only in the sideload flavors.
     */
    private fun desktopBrowserEntry(): List<SettingsRow> {
        val intent = Intent().setClassName(this, "dev.autobridge.projection.desktop.DesktopBrowserSettingsActivity")
            .takeIf { packageManager.resolveActivity(it, 0) != null } ?: return emptyList()
        return listOf(
            settingsEntry(
                getString(R.string.settings_desktop_browser),
                getString(R.string.settings_desktop_browser_caption),
                R.drawable.ic_browser_desktop,
                accent = dev.autobridge.ui.AutoBridgeDesign.ACCENT_WEB
            ) { startActivity(intent) }
        )
    }

    /**
     * Resolved by component name rather than referenced directly: the activity lives in a
     * flavor-specific source set, so the safe (Play) build does not have it and a direct
     * reference would not compile there. Null when this build/device has no Duo Screen.
     */
    private fun duoScreenIntent(): Intent? {
        val intent = Intent().setClassName(this, "dev.autobridge.projection.DuoScreenSettingsActivity")
        return intent.takeIf { packageManager.resolveActivity(it, 0) != null }
    }

    /** Settings > Advanced: the developer tools, kept out of the main Settings list. */
    private fun buildAdvancedScreen(): View = settingsListPage(
        title = getString(R.string.settings_advanced),
        subtitle = getString(R.string.advanced_subtitle),
        back = { goBack() },
        groups = listOf(
            SettingsGroup("", listOf(
                settingsEntry(
                    getString(R.string.advanced_diagnostics),
                    getString(R.string.advanced_diagnostics_caption),
                    R.drawable.ic_menu_diagnostics
                ) {
                    showPhoneScreen(PhoneScreen.DEVELOPER)
                },
                settingsEntry(
                    getString(R.string.advanced_storage),
                    getString(R.string.advanced_storage_caption),
                    R.drawable.ic_menu_storage
                ) {
                    startActivity(dev.autobridge.library.StorageSettingsActivity.intent(this))
                }
            ))
        )
    )

    /** Flips the safety bypass and rebuilds Settings so the switch row reflects the new state. */
    private fun toggleBypass() {
        val nowOn = dev.autobridge.safety.BypassPolicyStore.toggle()
        Toast.makeText(
            this,
            getString(if (nowOn) R.string.bypass_toast_on else R.string.bypass_toast_off),
            Toast.LENGTH_SHORT
        ).show()
        showPhoneScreen(PhoneScreen.SETTINGS, force = true)
    }

    /**
     * Settings > About, in three groups rather than one list of eight rows.
     *
     * The rows answer three different questions - how to say thanks, what this build is, and whose
     * work it stands on - and reading them as one column meant a donation row sat between the
     * licenses and the version number. Grouping also puts "Developed by" next to the two support
     * rows, where a person who has just decided to buy the coffee looks for who they are buying it
     * for.
     */
    private fun buildAboutScreen(): View = settingsListPage(
        title = getString(R.string.settings_about),
        subtitle = "AutoBridge ${BuildConfig.VERSION_NAME}",
        back = { goBack() },
        groups = listOf(
            // "Developed by", then the support card under it. SupportChannels keeps PromptPay off
            // the `safe` build (Google Play's payment policy).
            SettingsGroup(
                getString(R.string.about_group_support),
                rows = listOf(
                    settingsEntry(
                        getString(R.string.about_developer),
                        getString(R.string.about_developer_caption),
                        R.drawable.ic_menu_person
                    ) {
                        Toast.makeText(this@MainActivity, getString(R.string.about_developer_caption), Toast.LENGTH_SHORT).show()
                    }
                ),
                customRows = listOf(supportCard(framed = false))
            ),
            SettingsGroup(getString(R.string.about_group_app), listOf(
                settingsEntry(
                    getString(R.string.about_build_title),
                    "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    R.drawable.ic_browser_info
                ) {
                    dev.autobridge.obd.CodingGate.onBuildTap(this@MainActivity)?.let {
                        Toast.makeText(this@MainActivity, it, Toast.LENGTH_SHORT).show()
                    }
                },
                settingsEntry(
                    getString(R.string.about_check_update),
                    updateCheckCaption(),
                    R.drawable.ic_menu_update
                ) {
                    checkForUpdates()
                },
                settingsEntry(
                    getString(R.string.about_github),
                    "github.com/guitar-dev-io/autobridge",
                    R.drawable.ic_browser_code
                ) {
                    openInAppUrl(GITHUB_URL)
                },
                settingsEntry(
                    getString(R.string.about_facebook),
                    getString(R.string.about_facebook_caption),
                    R.drawable.ic_menu_community
                ) {
                    openInAppUrl(FACEBOOK_URL)
                }
            )),
            SettingsGroup(getString(R.string.about_group_credits), listOf(
                settingsEntry(
                    getString(R.string.about_credits),
                    getString(R.string.about_credits_caption),
                    R.drawable.ic_menu_credits
                ) {
                    showCreditsDialog()
                },
                settingsEntry(
                    getString(R.string.about_licenses),
                    getString(R.string.about_licenses_caption),
                    R.drawable.ic_browser_licenses
                ) {
                    showOpenSourceLicenses()
                }
            ))
        )
    )

    /** Settings &gt; About: full attribution for the open-source and third-party sources. */
    private fun showCreditsDialog() {
        android.app.AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(getString(R.string.about_credits_title))
            .setMessage(getString(R.string.about_credits_body))
            .setPositiveButton(getString(R.string.about_credits_close), null)
            .show()
    }

    /**
     * Opens [url] in an in-app browser tab (a Custom Tab over this screen), so a link from the app
     * (About, support, GitHub, the release page) neither throws the user out to another app nor
     * lands in AutoBridge's own browser. Falls back to the phone's browser when no tab opens.
     */
    private fun openInAppUrl(url: String) {
        if (!dev.autobridge.entertainment.BrowserLauncher.openTab(this, url)) openExternalUrl(url)
    }

    /** The phone's own browser: for what this app's browser should not handle (an APK download). */
    private fun openExternalUrl(url: String) {
        val opened = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
            true
        }.getOrDefault(false)
        if (!opened) {
            Toast.makeText(this, getString(R.string.about_no_browser), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * What the "Check for updates" row says before it is tapped: the installed version plus the
     * previous check's answer, or an invitation when there has not been one. This row is the only
     * place the installed version is shown in About, so it carries both jobs rather than repeating
     * the number in a separate row. [UpdateChecker] never runs on its own, so until the user asks
     * there is nothing to report beyond the version itself.
     */
    private fun updateCheckCaption(): String {
        if (updateCheckRunning) return getString(R.string.about_check_update_checking)
        val current = BuildConfig.VERSION_NAME
        val last = UpdateChecker.lastCheck(this)
            ?: return getString(R.string.about_check_update_caption, current)
        val checkedAt = android.text.format.DateUtils.getRelativeTimeSpanString(
            last.checkedAtEpochMillis,
            System.currentTimeMillis(),
            android.text.format.DateUtils.MINUTE_IN_MILLIS
        )
        return if (last.updateAvailable) {
            getString(R.string.about_check_update_caption_available, last.latestVersion, current, checkedAt)
        } else {
            getString(R.string.about_check_update_caption_latest, last.latestVersion, checkedAt)
        }
    }

    /** True while About's "Check for updates" is waiting on GitHub, so a second tap does not stack. */
    private var updateCheckRunning = false

    private fun checkForUpdates() {
        if (updateCheckRunning) return
        updateCheckRunning = true
        // A visible "loading" while GitHub answers: the check can take a few seconds on a slow
        // connection, and a single toast left no sign that anything was still happening.
        val progress = updateProgressDialog()
        if (currentScreen == PhoneScreen.ABOUT) showPhoneScreen(PhoneScreen.ABOUT, force = true)
        UpdateChecker.checkAsync(this) { result ->
            updateCheckRunning = false
            // The check outlives a back press or a rotation, so the activity may be gone by now.
            if (isFinishing || isDestroyed) return@checkAsync
            runCatching { progress.dismiss() }
            if (result is UpdateChecker.Result.Available) homeUpdate = result
            when (result) {
                is UpdateChecker.Result.Available -> showUpdateDialog(result)
                is UpdateChecker.Result.UpToDate -> Toast.makeText(
                    this,
                    getString(R.string.about_check_update_up_to_date, result.latestVersion),
                    Toast.LENGTH_SHORT
                ).show()
                is UpdateChecker.Result.Failed -> Toast.makeText(
                    this,
                    getString(R.string.about_check_update_failed, result.reason),
                    Toast.LENGTH_LONG
                ).show()
            }
            // Redraw so the row caption carries what was just learned.
            if (currentScreen == PhoneScreen.ABOUT) showPhoneScreen(PhoneScreen.ABOUT, force = true)
        }
    }

    /** A small non-blocking dialog with a spinner and "Checking for updates…". */
    private fun updateProgressDialog(): android.app.AlertDialog {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(20))
            addView(android.widget.ProgressBar(this@MainActivity).apply { isIndeterminate = true }, LinearLayout.LayoutParams(dp(36), dp(36)))
            addView(TextView(this@MainActivity).apply {
                text = getString(R.string.about_check_update_checking)
                textSize = 16f
                setPadding(dp(16), 0, 0, 0)
            })
        }
        return android.app.AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme()).setView(row).setCancelable(true).show()
    }

    /**
     * Home's own update check: once per app process, sideload builds only (the Play build is
     * updated by the store), and skipped when the last answer was "up to date" and recent. A newer
     * release becomes the card at the top of Home rather than a dialog over it.
     */
    private fun maybeCheckUpdateFromHome() {
        if (BuildConfig.AUTOBRIDGE_MODE == "SAFE" || homeUpdateChecked) return
        homeUpdateChecked = true
        val last = UpdateChecker.lastCheck(this)
        if (last != null && !last.updateAvailable &&
            System.currentTimeMillis() - last.checkedAtEpochMillis < HOME_UPDATE_RECHECK_MS
        ) return
        UpdateChecker.checkAsync(this) { result ->
            if (isFinishing || isDestroyed) return@checkAsync
            if (result !is UpdateChecker.Result.Available) return@checkAsync
            val dismissed = getSharedPreferences(PREFS_HOME_UPDATE, MODE_PRIVATE).getString(KEY_DISMISSED_VERSION, null)
            if (dismissed == result.release.versionName) return@checkAsync
            homeUpdate = result
            if (currentScreen == PhoneScreen.HOME) showPhoneScreen(PhoneScreen.HOME, force = true)
        }
    }

    /** Hides Home's update card for this release; a later release shows it again. */
    private fun dismissHomeUpdate() {
        homeUpdate?.let { update ->
            getSharedPreferences(PREFS_HOME_UPDATE, MODE_PRIVATE).edit()
                .putString(KEY_DISMISSED_VERSION, update.release.versionName).apply()
        }
        homeUpdate = null
        if (currentScreen == PhoneScreen.HOME) showPhoneScreen(PhoneScreen.HOME, force = true)
    }

    /**
     * Offers the newer release without installing anything itself: the APK is downloaded and
     * handed to the installer the user picks, which is where a decision to replace this app belongs.
     */
    private fun showUpdateDialog(update: UpdateChecker.Result.Available) {
        val release = update.release
        val notes = release.notes.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(12)
            .joinToString("\n")
            .take(600)
        val message = buildString {
            append(getString(R.string.about_update_message, release.versionName, update.currentVersion))
            if (notes.isNotEmpty()) append("\n\n").append(notes)
        }
        android.app.AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(getString(R.string.about_update_title))
            .setMessage(message)
            .setNeutralButton(getString(R.string.about_update_release_page)) { _, _ ->
                openInAppUrl(release.pageUrl)
            }
            .setNegativeButton(getString(R.string.about_update_later), null)
            .setPositiveButton(getString(R.string.about_update_download)) { _, _ ->
                val apkUrl = release.apkUrl
                if (apkUrl == null) openInAppUrl(release.pageUrl) else maintenance.downloadAndOfferInstall(apkUrl)
            }
            .show()
    }

    /**
     * Opens the generated Play-services license list when present, otherwise the LICENSE on
     * GitHub, so the row is never a dead end.
     */
    private fun showOpenSourceLicenses() {
        val opened = runCatching {
            startActivity(Intent(this, Class.forName("com.google.android.gms.oss.licenses.OssLicensesMenuActivity")))
            true
        }.getOrDefault(false)
        if (!opened) openInAppUrl("$GITHUB_URL/blob/main/LICENSE")
    }

    private fun debugStateText(): String {
        val runtime = RuntimeContextStore.context.value
        return buildString {
            appendLine("Mode:          ${runtime.mode.name}")
            appendLine("Environment:   ${runtime.environment.name}")
            appendLine("Connected:     ${runtime.connected}")
            appendLine("Vehicle state: ${runtime.vehicleState.name}")
            appendLine("Car profile:   ${dev.autobridge.profile.ActiveCarProfile.label}")
            appendLine("Feature:       ${runtime.currentFeature?.name ?: "—"}")
            appendLine("Pipeline:      ${ScreenOffController.pipelineMode.name}")
            appendLine("Mirroring:     ${MirrorCoordinator.isMirroring}")
            append("Dev mode:      ${DevMode.isEnabled}")
        }
    }

    private fun composeScreen(content: @androidx.compose.runtime.Composable () -> Unit): View =
        ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent { AutoBridgePhoneTheme { content() } }
        }

    /**
     * Control: on-the-car transport, one Open/search-or-Type input, Quick Actions and Queue /
     * Recent / Favorites — the former Control tab, Bridge controller and History button, merged.
     */
    private fun buildControlScreen(): View = composeScreen {
        dev.autobridge.ui.ControlScreen(
            context = this@MainActivity,
            onBack = { goBack() },
            onOpenHistory = { showPhoneScreen(PhoneScreen.CONTROL_HISTORY) },
            onOpenConnection = { showPhoneScreen(PhoneScreen.CAR_CONNECTION) }
        )
    }

    private fun buildCommandHistoryScreen(): View = composeScreen {
        dev.autobridge.ui.CommandHistoryScreen(context = this@MainActivity, onBack = { goBack() })
    }

    private fun buildAgentCommandsScreen(): View = composeScreen {
        dev.autobridge.ui.AgentCommandsScreen(
            context = this@MainActivity,
            onBack = { goBack() },
            onOpenHistory = { showPhoneScreen(PhoneScreen.CONTROL_HISTORY) }
        )
    }

    /**
     * Settings > Input & Touch. The touch rows used to sit inside Mirror settings; they are the
     * same rows and handlers, only grouped on their own page.
     */
    private fun buildInputTouchScreen(): View {
        val content = screenContent()
        content.addView(
            screenHeader(
                getString(R.string.settings_input_touch),
                getString(R.string.input_subtitle),
                back = { goBack() }
            )
        )
        content.addView(sectionLabel(getString(R.string.input_section_touch)))
        addCard(
            content,
            settingRow(
                getString(R.string.input_touch_control),
                getString(R.string.input_touch_control_caption),
                getString(R.string.input_open),
                onClick = { openTouchSettings() }
            ),
            top = 4
        )
        addCard(
            content,
            settingRow(
                getString(R.string.input_backend),
                getString(R.string.input_backend_caption),
                inputBackendLabel(),
                onClick = { openTouchSettings() }
            ),
            top = 8
        )
        addCard(
            content,
            settingSwitchRow(
                getString(R.string.input_real_touch),
                getString(R.string.input_real_touch_caption),
                checked = MirrorSettings.realTouchEnabled,
                enabled = ShizukuInputBackend.isRealTouchAvailable || MirrorSettings.realTouchEnabled
            ) { enabled -> onRealTouchToggled(enabled) },
            top = 8
        )
        shizukuTouchCard()?.let { addCard(content, it, top = 8) }
        return screenScroll(content)
    }

    private fun buildAppsScreen(): View {
        val content = screenContent()
        // "App launcher" was misleading: tapping a row opens that app's profile, it does not launch
        // it. The star on each row is what adds it to Favorites (stored in QuickAppsStore, the one favorites list).
        content.addView(
            // Apps & profiles: reached from Settings now, no longer a bottom tab.
            screenHeader(getString(R.string.apps_title), getString(R.string.apps_subtitle), back = { goBack() })
        )

        val search = EditText(this).apply {
            hint = getString(R.string.apps_search_hint)
            textSize = 14f
            isSingleLine = true
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_MUTED)
            setPadding(dp(14), 0, dp(14), 0)
            background = roundedBackground(COLOR_SURFACE, COLOR_BORDER)
            setText(appSearchQuery)
        }
        content.addView(search, LinearLayout.LayoutParams(-1, dp(46)).apply { bottomMargin = dp(10) })

        val filters = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val favorites = TextView(this)
        val allApps = TextView(this)
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun refreshAppFilter() {
            val installed = InstalledAppRepository.listLaunchableApps(this)
            QuickAppsStore.syncFavorites(this, installed)
            val quickCount = QuickAppsStore.enabledInstalledApps(this, installed).size
            if (appsFavoritesOnly && quickCount == 0) appsFavoritesOnly = false
            // The counts say up front whether switching tabs will show anything.
            styleFilter(favorites, getString(R.string.apps_filter_favorites, quickCount), appsFavoritesOnly)
            styleFilter(
                allApps,
                getString(R.string.apps_filter_all, installed.size),
                !appsFavoritesOnly
            )
        }
        appsFilterRefresh = ::refreshAppFilter
        favorites.setOnClickListener {
            appsFavoritesOnly = true
            refreshAppFilter()
            renderAppGrid(grid)
        }
        allApps.setOnClickListener {
            appsFavoritesOnly = false
            refreshAppFilter()
            renderAppGrid(grid)
        }
        favorites.minHeight = dp(38)
        filters.addView(favorites, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(5) })
        allApps.minHeight = dp(38)
        filters.addView(allApps, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(5) })
        content.addView(filters)
        content.addView(grid, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                appSearchQuery = s?.toString().orEmpty()
                renderAppGrid(grid)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        refreshAppFilter()
        renderAppGrid(grid)
        return screenScroll(content)
    }

    private fun buildProfileScreen(): View {
        val app = selectedApp ?: return buildAppsScreen()
        val content = screenContent()
        val quickApp = QuickAppsStore.list(this).firstOrNull { it.packageName == app.packageName }
        val profileId = quickApp?.profileId ?: "default"
        val profile = PerAppProfileStore.profile(this, app.packageName, profileId)
        val decision = SmartModeResolver.resolve(app.packageName, profile)
        val isQuickApp = quickApp?.enabled == true
        content.addView(
            screenHeader(
                title = app.label,
                subtitle = getString(R.string.profiles_app_subtitle, profileId),
                back = { goBack() },
                action = (if (isQuickApp) "★" else "☆") to {
                    QuickAppsStore.setEnabled(this, app, !isQuickApp, profileId)
                    Toast.makeText(
                        this,
                        getString(
                            if (isQuickApp) R.string.profiles_removed_from_favorites
                            else R.string.profiles_added_to_favorites
                        ),
                        Toast.LENGTH_SHORT
                    ).show()
                    showPhoneScreen(PhoneScreen.PROFILE)
                }
            )
        )

        val identity = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedBackground(COLOR_SURFACE, COLOR_BORDER)
        }
        identity.addView(appIconView(app, dp(52)), LinearLayout.LayoutParams(dp(52), dp(52)))
        val identityText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        identityText.addView(boldText(app.label, 17f))
        identityText.addView(mutedText(app.packageName))
        identity.addView(identityText, LinearLayout.LayoutParams(0, -2, 1f))
        addCard(content, identity, top = 4)

        addCard(
            content,
            settingRow(
                getString(R.string.profiles_smart_mode),
                decision.reason,
                decision.mode.name
            ),
            top = 8
        )
        
        // ปลดล็อกการเรียกเปิดแอปโดยตรง
        addCard(content, actionCard(getString(R.string.profiles_use_profile), primary = true) {
            if (!QuickAppLauncher.launch(this, app.packageName, profileId)) {
                Toast.makeText(
                    this,
                    getString(R.string.profiles_launch_failed, app.label),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }, top = 12)

        content.addView(sectionLabel(getString(R.string.profiles_section_launch)))
        addCard(
            content,
            settingSwitchRow(
                getString(R.string.profiles_auto_mirror),
                getString(R.string.profiles_auto_mirror_caption),
                checked = profile.autoMirror,
                enabled = true
            ) { enabled ->
                PerAppProfileStore.save(this, profile.copy(autoMirror = enabled))
                showPhoneScreen(PhoneScreen.PROFILE)
            },
            top = 4
        )
        addCard(
            content,
            settingSwitchRow(
                getString(R.string.profiles_auto_fullscreen),
                getString(R.string.profiles_auto_fullscreen_caption),
                checked = profile.autoFullscreen,
                enabled = true
            ) { enabled ->
                PerAppProfileStore.save(this, profile.copy(autoFullscreen = enabled))
                showPhoneScreen(PhoneScreen.PROFILE)
            },
            top = 8
        )

        content.addView(sectionLabel(getString(R.string.mirror_section_display)))
        addCard(
            content,
            settingSwitchRow(
                getString(R.string.profiles_force_landscape),
                getString(R.string.profiles_force_landscape_caption),
                checked = profile.rotationMode == RotationMode.LANDSCAPE,
                enabled = true
            ) { enabled ->
                PerAppProfileStore.setForceLandscape(this, app.packageName, enabled, profileId)
                if (enabled && !QuickAppLauncher.hasLandscapePermission(this)) {
                    Toast.makeText(
                        this,
                        getString(R.string.profiles_needs_write_settings),
                        Toast.LENGTH_LONG
                    ).show()
                    QuickAppLauncher.requestLandscapePermission(this)
                }
            },
            top = 4
        )
        addCard(
            content,
            settingRow(
                getString(R.string.profiles_scale),
                getString(R.string.profiles_stored_preference),
                profile.scaleMode.name,
                onClick = { cycleProfileScale(app.packageName, profileId) }
            ),
            top = 8
        )
        addCard(
            content,
            settingRow(
                getString(R.string.profiles_resolution),
                getString(R.string.profiles_stored_preference),
                profile.preferredResolution?.name ?: ResolutionPreset.AUTO.name,
                onClick = { cycleProfileResolution(app.packageName, profileId) }
            ),
            top = 8
        )
        addCard(
            content,
            settingRow(
                getString(R.string.profiles_frame_rate),
                getString(R.string.profiles_stored_renderer_target),
                profile.preferredFps?.let { "$it FPS" } ?: getString(R.string.profiles_fps_system),
                onClick = { cycleProfileFps(app.packageName, profileId) }
            ),
            top = 8
        )

        content.addView(sectionLabel(getString(R.string.profiles_section_touch_audio)))
        addCard(
            content,
            settingSwitchRow(
                getString(R.string.input_touch_control),
                getString(R.string.profiles_touch_backend_caption, inputBackendLabel()),
                checked = profile.touchEnabled,
                enabled = true
            ) { enabled ->
                PerAppProfileStore.save(this, profile.copy(touchEnabled = enabled))
                showPhoneScreen(PhoneScreen.PROFILE)
            },
            top = 4
        )
        addCard(
            content,
            settingRow(
                getString(R.string.profiles_audio_output),
                getString(R.string.profiles_audio_output_caption),
                profile.audioMode.name,
                onClick = { cycleProfileAudio(app.packageName, profileId) }
            ),
            top = 8
        )
        addCard(
            content,
            settingSwitchRow(
                getString(R.string.profiles_keep_screen_on),
                getString(R.string.profiles_keep_screen_on_caption),
                checked = profile.keepPhoneScreenOn,
                enabled = true
            ) { enabled ->
                PerAppProfileStore.save(this, profile.copy(keepPhoneScreenOn = enabled))
                showPhoneScreen(PhoneScreen.PROFILE)
            },
            top = 8
        )
        addCard(
            content,
            actionCard(getString(R.string.profiles_reset), destructive = true) {
                PerAppProfileStore.reset(this, app.packageName, profileId)
                Toast.makeText(
                    this,
                    getString(R.string.profiles_reset_done),
                    Toast.LENGTH_SHORT
                ).show()
                showPhoneScreen(PhoneScreen.PROFILE)
            },
            top = 16
        )
        return screenScroll(content)
    }

    private fun buildMirrorSettingsScreen(): View {
        val content = screenContent()
        content.addView(
            screenHeader(
                getString(R.string.settings_display_mirror),
                getString(R.string.mirror_subtitle),
                back = { goBack() }
            )
        )

        // Phone-side projection start (needs the MediaProjection consent prompt on this phone).
        // It used to be the Control Center's START MIRROR button.
        addCard(
            content,
            dev.autobridge.ui.MirrorStatusCard(
                this,
                onStart = { requestScreenCapture() },
                onStop = { ProjectionService.stop(this, "settings") }
            ),
            top = 4
        )

        // Experimental: one app (Google Maps) instead of the whole phone. See LiveMapFeature.
        val liveMap = dev.autobridge.livemap.LiveMapFeature
        addCard(
            content,
            settingRow(
                getString(R.string.live_map_title),
                getString(R.string.live_map_subtitle),
                getString(
                    when {
                        !liveMap.isSupported -> R.string.live_map_unsupported
                        liveMap.isEnabled(this) -> R.string.live_map_row_on
                        else -> R.string.live_map_row_off
                    }
                ),
                onClick = { startActivity(dev.autobridge.livemap.LiveMapActivity.intent(this)) }
            ),
            top = 8
        )

        content.addView(sectionLabel(getString(R.string.mirror_section_display)))
        addCard(
            content,
            settingRow(
                getString(R.string.mirror_resolution),
                getString(R.string.mirror_resolution_caption),
                getString(R.string.mirror_value_auto)
            ),
            top = 4
        )
        addCard(
            content,
            settingRow(getString(R.string.mirror_frame_rate), frameRateSubtitle(), frameRateValue()),
            top = 8
        )
        addCard(
            content,
            settingSwitchRow(
                getString(R.string.performance_mode),
                getString(R.string.performance_mode_caption, performanceLevelLabel()),
                checked = dev.autobridge.display.PerformanceMode.enabled,
                enabled = true
            ) { on ->
                dev.autobridge.display.PerformanceMode.setEnabled(this, on)
                showPhoneScreen(PhoneScreen.MIRROR_SETTINGS, force = true)
            },
            top = 8
        )
        addCard(
            content,
            settingRow(
                getString(R.string.mirror_renderer),
                getString(R.string.mirror_renderer_caption),
                ScreenOffController.pipelineMode.name,
                onClick = { cyclePipelineMode() }
            ),
            top = 8
        )
        addCard(content, scaleModeOptions(), top = 8)
        addCard(
            content,
            settingRow(
                getString(R.string.mirror_rotation),
                mirrorRotationSubtitle(),
                mirrorRotationValue(),
                onClick = { cycleMirrorRotation() }
            ),
            top = 8
        )
        addCard(
            content,
            settingSwitchRow(
                getString(R.string.mirror_landscape_global),
                getString(R.string.mirror_landscape_global_caption),
                checked = MirrorOrientationController.isEnabled,
                enabled = true
            ) { toggleLandscapeMirror() },
            top = 8
        )
        addCard(
            content,
            settingRow(
                getString(R.string.mirror_crop),
                getString(R.string.mirror_crop_caption),
                getString(R.string.mirror_value_auto)
            ),
            top = 8
        )

        content.addView(sectionLabel(getString(R.string.mirror_section_advanced)))
        addCard(
            content,
            settingRow(
                getString(R.string.mirror_head_unit_profile),
                headUnitProfileSubtitle(),
                dev.autobridge.profile.ActiveCarProfile.label,
                onClick = { startActivity(Intent(this, dev.autobridge.profile.CarProfilesActivity::class.java)) }
            ),
            top = 4
        )
        addCard(
            content,
            settingRow(
                getString(R.string.mirror_screen_off),
                getString(ScreenOffController.statusRes()),
                screenOffBehaviorValue()
            ),
            top = 8
        )
        addCard(
            content,
            settingSwitchRow(
                getString(R.string.mirror_panel_off),
                getString(R.string.mirror_panel_off_caption),
                checked = MirrorSettings.screenOffOnAutoDim,
                enabled = ScreenOffController.panelOffAvailable() || MirrorSettings.screenOffOnAutoDim
            ) { enabled -> onPanelOffToggled(enabled) },
            top = 8
        )
        adbHelperIntent()?.let { intent ->
            addCard(content, settingRow(
                getString(R.string.adb_helper_title),
                getString(R.string.adb_helper_caption),
                getString(
                    if (ShizukuInputBackend.isHelperActive) R.string.adb_helper_on else R.string.adb_helper_connect
                ),
                onClick = { startActivity(intent) }
            ), top = 8)
        }
        addCard(content, settingRow(
            getString(R.string.mirror_dim_now),
            getString(ScreenPowerController.statusRes()),
            getString(R.string.mirror_apply),
            onClick = {
                if (ScreenPowerController.needsDimPermission(this)) {
                    Toast.makeText(this, getString(R.string.mirror_dim_needs_permission), Toast.LENGTH_LONG).show()
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:$packageName")
                        )
                    )
                    return@settingRow
                }
                val applied = ScreenPowerController.dimNow()
                Toast.makeText(
                    this,
                    if (applied) getString(ScreenPowerController.statusRes())
                    else getString(R.string.mirror_start_first),
                    Toast.LENGTH_SHORT
                ).show()
                showPhoneScreen(PhoneScreen.MIRROR_SETTINGS)
            }
        ), top = 8)
        addCard(content, settingRow(
            getString(R.string.mirror_restore_screen),
            getString(R.string.mirror_restore_screen_caption),
            getString(R.string.mirror_restore),
            onClick = {
                val restored = ScreenPowerController.restorePhoneScreen()
                Toast.makeText(
                    this,
                    if (restored) getString(R.string.mirror_display_restored)
                    else getString(ScreenPowerController.statusRes()),
                    Toast.LENGTH_SHORT
                ).show()
                showPhoneScreen(PhoneScreen.MIRROR_SETTINGS)
            }
        ), top = 8)
        // Real touch injection, Input backend and the Shizuku card moved to Settings > Input & Touch.

        content.addView(sectionLabel(getString(R.string.mirror_section_automation)))
        addCard(
            content,
            settingSwitchRow(
                getString(R.string.mirror_prevent_sleep),
                getString(R.string.mirror_prevent_sleep_caption),
                checked = MirrorSettings.preventScreenSleep,
                enabled = true
            ) { enabled ->
                SettingsStore.persistPreventScreenSleep(this, enabled)
                ProjectionService.refreshScreenPowerPolicy(this)
                showPhoneScreen(PhoneScreen.MIRROR_SETTINGS)
            },
            top = 4
        )
        addCard(
            content,
            settingRow(
                getString(R.string.mirror_auto_dim),
                getString(R.string.mirror_auto_dim_caption),
                autoDimLabel(),
                onClick = { cycleAutoDimDelay() }
            ),
            top = 8
        )
        addCard(
            content,
            settingSwitchRow(
                getString(R.string.mirror_stop_on_disconnect),
                getString(R.string.mirror_stop_on_disconnect_caption),
                checked = MirrorSettings.stopOnDisconnect,
                enabled = true
            ) { enabled ->
                SettingsStore.persistStopOnDisconnect(this, enabled)
                showPhoneScreen(PhoneScreen.MIRROR_SETTINGS)
            },
            top = 8
        )
        return screenScroll(content)
    }

    /**
     * Settings > Advanced > Diagnostics: logs and crash reports, the same Send log as Settings, and the
     * internal values (mode, environment such as REAL_CAR/DHU, raw vehicle state, renderer) that
     * user-facing screens deliberately do not show.
     */
    private fun buildDeveloperScreen(): View {
        val content = screenContent()
        content.addView(
            screenHeader(
                getString(R.string.advanced_diagnostics),
                getString(R.string.diag_subtitle),
                back = { goBack() }
            )
        )

        addCard(
            content,
            actionCard(getString(R.string.settings_send_log), primary = true) { maintenance.sendLogReport() },
            top = 4
        )

        content.addView(sectionLabel(getString(R.string.diag_section_log)))
        val logView = TextView(this).apply {
            developerLogView = this
            textSize = 13f
            setTextColor(COLOR_TEXT)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = roundedBackground(COLOR_SURFACE, COLOR_BORDER)
            text = StructuredLog.format(limit = 30).ifEmpty { getString(R.string.diag_no_log) }
        }
        addCard(content, logView, top = 4)

        val logActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        logActions.addView(
            actionCard(getString(R.string.diag_copy_log)) { copyDiagnosticsToClipboard() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
        )
        logActions.addView(
            actionCard(getString(R.string.diag_refresh)) { refreshStatus() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
                marginEnd = dp(6)
            }
        )
        logActions.addView(
            actionCard(getString(R.string.diag_clear), destructive = true) {
                StructuredLog.clear()
                MirrorDiagnostics.clearEvents()
                refreshStatus()
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) }
        )
        addCard(content, logActions, top = 8)

        // Survives the process dying, which the in-memory log above does not. This is the only way
        // to see why the app died on a head unit when the phone running it is in someone's car and
        // `adb logcat` is not an option.
        content.addView(sectionLabel(getString(R.string.diag_section_crash)))
        val crashView = TextView(this).apply {
            crashReportView = this
            textSize = 13f
            setTextColor(COLOR_TEXT)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = roundedBackground(COLOR_SURFACE, COLOR_BORDER)
            text = crashReportSummary()
        }
        addCard(content, crashView, top = 4)

        addCard(
            content,
            actionCard(getString(R.string.diag_clear), destructive = true) {
                CrashReportStore.clear(this)
                crashReportView?.text = crashReportSummary()
            },
            top = 8
        )

        content.addView(sectionLabel(getString(R.string.diag_section_mirror_events)))
        val mirrorEventsView = TextView(this).apply {
            developerMirrorEventsView = this
            textSize = 13f
            setTextColor(COLOR_TEXT)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = roundedBackground(COLOR_SURFACE, COLOR_BORDER)
            text = MirrorDiagnostics.format(limit = 30).ifEmpty { getString(R.string.diag_no_mirror_events) }
        }
        addCard(content, mirrorEventsView, top = 4)

        // Refreshed by the 1s status tick.
        content.addView(sectionLabel(getString(R.string.advanced_debug_subtitle)))
        val state = TextView(this).apply {
            debugStateView = this
            textSize = 13f
            setTextColor(COLOR_TEXT)
            typeface = Typeface.MONOSPACE
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedBackground(COLOR_SURFACE, COLOR_BORDER)
            text = debugStateText()
        }
        addCard(content, state, top = 4)

        content.addView(sectionLabel(getString(R.string.diag_section_webview)))
        val drmView = TextView(this).apply {
            text = dev.autobridge.browser.WebDrmDiagnostics.collect(this@MainActivity).formatted()
            textSize = 13f
            setTextColor(COLOR_TEXT)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = roundedBackground(COLOR_SURFACE, COLOR_BORDER)
        }
        addCard(content, drmView, top = 4)
        addCard(content, mutedText(getString(R.string.drm_diagnostics_disclaimer)), top = 4)
        return screenScroll(content)
    }

    /**
     * Settings > Car & Connection (the old Devices tab). The vehicle card is live from
     * RuntimeContextStore; the rows reuse the existing Car setup activity.
     */
    private fun buildCarConnectionScreen(): View = composeScreen {
        dev.autobridge.ui.CarConnectionScreen(
            onBack = { goBack() },
            load = { myCarState() },
            onOpenProfiles = { startActivity(Intent(this, dev.autobridge.profile.CarProfilesActivity::class.java)) },
            onOpenSetup = { startActivity(dev.autobridge.mirror.MirrorSetupActivity.intent(this)) },
            onAutoStartChange = { enable ->
                // Android 12+ only delivers the Bluetooth connect broadcast to an app holding the
                // permission, and Car setup is where it is asked for; a switch that cannot fire stays off.
                if (enable && !dev.autobridge.media.MediaAutoStart.hasBluetoothPermission(this)) {
                    startActivity(dev.autobridge.mirror.MirrorSetupActivity.intent(this))
                } else {
                    dev.autobridge.media.MediaAutoStart.setEnabled(this, enable)
                }
            },
            links = listOf(
                dev.autobridge.ui.SettingsLink(
                    R.drawable.ic_menu_map,
                    getString(R.string.trip_title),
                    getString(R.string.trip_settings_caption)
                ) { startActivity(dev.autobridge.trip.TripActivity.intent(this)) },
                dev.autobridge.ui.SettingsLink(
                    R.drawable.ic_menu_tablet,
                    getString(R.string.rear_settings_title),
                    getString(R.string.rear_settings_caption)
                ) { startActivity(dev.autobridge.rear.wifi.RearScreenSettingsActivity.intent(this)) },
                dev.autobridge.ui.SettingsLink(
                    R.drawable.ic_tile_mirror,
                    getString(R.string.legacy_title),
                    getString(R.string.legacy_settings_caption)
                ) { startActivity(dev.autobridge.legacylink.LegacyLinkSettingsActivity.intent(this)) },
                dev.autobridge.ui.SettingsLink(
                    R.drawable.ic_menu_backup,
                    getString(R.string.backup_title),
                    getString(R.string.backup_settings_caption)
                ) { startActivity(dev.autobridge.backup.BackupActivity.intent(this)) }
            )
        )
    }

    /** What My Car shows, read from each tool's own store; see [dev.autobridge.mycar.MyCarFacts]. */
    private fun myCarState(): dev.autobridge.ui.MyCarState {
        val facts = dev.autobridge.mycar.MyCarFacts
        val design = dev.autobridge.ui.AutoBridgeDesign
        val now = System.currentTimeMillis()
        fun color(argb: Int) = androidx.compose.ui.graphics.Color(argb)

        val spot = dev.autobridge.parking.ParkingStore.get(this)
        val parking = dev.autobridge.ui.MyCarTile(
            R.drawable.ic_car_parking, color(design.ACCENT_TV), getString(R.string.parking_title),
            value = spot?.let { dev.autobridge.core.state.RecentActivityStore.relativeAge(this, it.savedMs, now) }
                ?: getString(R.string.my_car_parking_empty),
            caption = spot?.note?.takeIf { it.isNotBlank() },
            tone = if (spot == null) dev.autobridge.mycar.MyCarFacts.Tone.EMPTY else dev.autobridge.mycar.MyCarFacts.Tone.NORMAL
        ) { startActivity(dev.autobridge.parking.ParkingActivity.intent(this)) }

        val fuelEntries = dev.autobridge.fuel.FuelLogStore.all(this)
        val ev = dev.autobridge.fuel.FuelLogStore.isEv(this)
        val maintenanceItems = dev.autobridge.maintenance.MaintenanceStore.all(this)
        val headline = facts.maintenanceHeadline(
            dev.autobridge.maintenance.MaintenanceStats.ordered(
                maintenanceItems,
                dev.autobridge.maintenance.MaintenanceStore.currentOdometer(this),
                now,
                kmPerDay = dev.autobridge.maintenance.MaintenanceStore.kmPerDay(this)
            )
        )
        val maintenance = dev.autobridge.ui.MyCarTile(
            R.drawable.ic_car_maintenance, color(design.ACCENT_RADIO), getString(R.string.maint_title),
            value = headline?.item?.name ?: getString(R.string.my_car_maint_empty),
            caption = headline?.let { dev.autobridge.maintenance.MaintenanceText.standing(this, it) },
            tone = facts.maintenanceTone(headline)
        ) { startActivity(dev.autobridge.maintenance.MaintenanceActivity.intent(this)) }

        val fuelFact = facts.fuel(dev.autobridge.fuel.FuelStats.summarize(fuelEntries, now))
        val number = java.text.NumberFormat.getNumberInstance().apply { minimumFractionDigits = 1; maximumFractionDigits = 1 }
        val fuel = dev.autobridge.ui.MyCarTile(
            R.drawable.ic_car_fuel, color(design.ACCENT_FILES), getString(if (ev) R.string.fuel_title_ev else R.string.fuel_title),
            value = when (fuelFact) {
                is dev.autobridge.mycar.MyCarFacts.Fuel.Average -> getString(
                    if (ev) R.string.fuel_km_per_kwh_value else R.string.fuel_km_per_liter_value, number.format(fuelFact.kmPerUnit)
                )
                is dev.autobridge.mycar.MyCarFacts.Fuel.Logged -> resources.getQuantityString(R.plurals.my_car_fuel_logged, fuelFact.fillUps, fuelFact.fillUps)
                dev.autobridge.mycar.MyCarFacts.Fuel.Empty -> getString(R.string.my_car_fuel_empty)
            },
            caption = when (fuelFact) {
                is dev.autobridge.mycar.MyCarFacts.Fuel.Average -> resources.getQuantityString(R.plurals.my_car_fuel_average_of, fuelFact.fillUps, fuelFact.fillUps)
                is dev.autobridge.mycar.MyCarFacts.Fuel.Logged -> getString(R.string.my_car_fuel_no_average)
                dev.autobridge.mycar.MyCarFacts.Fuel.Empty -> null
            },
            tone = if (fuelFact == dev.autobridge.mycar.MyCarFacts.Fuel.Empty) dev.autobridge.mycar.MyCarFacts.Tone.EMPTY else dev.autobridge.mycar.MyCarFacts.Tone.NORMAL
        ) { startActivity(dev.autobridge.fuel.FuelLogActivity.intent(this)) }

        val month = dev.autobridge.expense.CostStats.thisMonth(
            dev.autobridge.expense.CostStats.monthly(fuelEntries, dev.autobridge.expense.ExpenseStore.all(this)), now
        )
        val monthTotal = facts.monthTotal(month)
        val costs = dev.autobridge.ui.MyCarTile(
            R.drawable.ic_car_costs, color(design.ACCENT_SYSTEM), getString(R.string.costs_title),
            value = monthTotal?.let { getString(R.string.costs_baht, dev.autobridge.expense.CostsActivity.money(it)) }
                ?: getString(R.string.my_car_costs_empty),
            caption = monthTotal?.let { getString(R.string.my_car_costs_this_month) },
            tone = if (monthTotal == null) dev.autobridge.mycar.MyCarFacts.Tone.EMPTY else dev.autobridge.mycar.MyCarFacts.Tone.NORMAL
        ) { startActivity(dev.autobridge.expense.CostsActivity.intent(this)) }

        val cards = dev.autobridge.emergency.EmergencyStore.all(this).size
        val emergency = dev.autobridge.ui.MyCarTile(
            R.drawable.ic_car_emergency, color(design.ACCENT_VIDEO), getString(R.string.emergency_title),
            value = if (cards > 0) resources.getQuantityString(R.plurals.my_car_emergency_count, cards, cards)
                else getString(R.string.my_car_emergency_empty),
            caption = if (cards > 0) getString(R.string.my_car_emergency_caption) else null,
            tone = if (cards > 0) dev.autobridge.mycar.MyCarFacts.Tone.NORMAL else dev.autobridge.mycar.MyCarFacts.Tone.EMPTY
        ) { startActivity(dev.autobridge.emergency.EmergencyActivity.intent(this)) }

        val breakHours = dev.autobridge.breakreminder.BreakReminder.hours(this)
        val breakTile = dev.autobridge.ui.MyCarTile(
            R.drawable.ic_car_break, color(design.ACCENT_FAVORITE), getString(R.string.break_reminder_title),
            value = breakReminderCaption(),
            caption = null,
            tone = if (breakHours == 0) dev.autobridge.mycar.MyCarFacts.Tone.EMPTY else dev.autobridge.mycar.MyCarFacts.Tone.NORMAL
        ) { showBreakReminderChoice() }

        val readiness = dev.autobridge.mirror.MirrorReadinessProbe.read(this)
        val next = dev.autobridge.mirror.MirrorReadiness.nextAction(readiness)
        val battery = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val odometer = dev.autobridge.maintenance.MaintenanceStore.currentOdometer(this)
        val kmPerDay = dev.autobridge.maintenance.MaintenanceStore.kmPerDay(this)
        val whole = java.text.NumberFormat.getIntegerInstance()
        val stats = buildList {
            // Fuel economy and odometer are plain readings, so no bar: neither is a share of anything.
            add(
                dev.autobridge.ui.MyCarStat(
                    getString(if (ev) R.string.my_car_stat_economy_ev else R.string.my_car_stat_economy),
                    fuel.value, fuel.caption, null, fuel.tone
                )
            )
            add(
                dev.autobridge.ui.MyCarStat(
                    getString(R.string.my_car_stat_odometer),
                    odometer?.let { getString(R.string.my_car_km_value, whole.format(it.toLong())) } ?: "—",
                    kmPerDay?.let { getString(R.string.my_car_stat_per_day, whole.format(it.toLong())) },
                    null,
                    if (odometer == null) dev.autobridge.mycar.MyCarFacts.Tone.EMPTY else dev.autobridge.mycar.MyCarFacts.Tone.NORMAL
                )
            )
            // The bar is how much of the item's interval is used up, the same figure the Maintenance page draws.
            add(
                dev.autobridge.ui.MyCarStat(
                    getString(R.string.my_car_stat_next_service),
                    headline?.let { dev.autobridge.maintenance.MaintenanceText.standing(this@MainActivity, it) } ?: "—",
                    headline?.item?.name,
                    headline?.let { facts.intervalUsed(it) },
                    facts.maintenanceTone(headline)
                )
            )
            val batteryPercent = battery?.let {
                val level = it.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
                val scale = it.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) level * 100 / scale else null
            }
            add(
                dev.autobridge.ui.MyCarStat(
                    getString(R.string.my_car_phone_battery),
                    batteryText(battery),
                    temperatureText(battery).takeIf { it != getString(R.string.my_car_no_reading) },
                    batteryPercent?.let { it / 100f },
                    if (batteryPercent != null && batteryPercent < 20) dev.autobridge.mycar.MyCarFacts.Tone.WARN else dev.autobridge.mycar.MyCarFacts.Tone.NORMAL
                )
            )
        }

        return dev.autobridge.ui.MyCarState(
            vehicleTitle = dev.autobridge.profile.ActiveCarProfile.custom?.name ?: getString(R.string.car_connection_my_car),
            profileLabel = dev.autobridge.profile.ActiveCarProfile.label,
            stats = stats,
            tiles = listOf(parking, maintenance, fuel, costs, emergency, breakTile),
            battery = batteryText(battery),
            temperature = temperatureText(battery),
            setupCaption = when {
                readiness.projecting -> getString(R.string.setup_subtitle_running)
                next == null -> getString(R.string.setup_subtitle_ready)
                else -> getString(R.string.setup_subtitle_next, dev.autobridge.mirror.MirrorReadinessProbe.stepTitle(this, next.step))
            },
            autoStart = dev.autobridge.media.MediaAutoStart.isEnabled(this)
        )
    }

    /** "99% ⚡" from the sticky battery broadcast, or "—" when the phone gave no reading. */
    private fun batteryText(battery: Intent?): String {
        val level = battery?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level < 0 || scale <= 0) return getString(R.string.my_car_no_reading)
        val status = battery?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
        val charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING || status == android.os.BatteryManager.BATTERY_STATUS_FULL
        val percent = level * 100 / scale
        return if (charging) "$percent% \u26A1" else "$percent%"
    }

    /** The battery's own temperature sensor, in tenths of a degree; "—" when absent. */
    private fun temperatureText(battery: Intent?): String {
        val tenths = battery?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        if (tenths == Int.MIN_VALUE || tenths <= 0) return getString(R.string.my_car_no_reading)
        return String.format(java.util.Locale.getDefault(), "%.1f\u00B0C", tenths / 10.0)
    }

    // Helper functions and UI components
    private fun screenContent() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    private fun screenScroll(content: View) = ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        addView(content)
    }

    /**
     * Header for the legacy phone screens (Applications, Profiles, Devices, Debug, Mirror
     * settings). It delegates to [dev.autobridge.ui.AutoBridgeDesign.header] so those screens get
     * the same circular back button, title and quiet caption as the launcher, the library and the
     * player, instead of their own small-caps eyebrow above a bare arrow.
     */
    private fun screenHeader(
        title: String,
        subtitle: String,
        back: (() -> Unit)? = null,
        action: Pair<String, () -> Unit>? = null
    ): View = dev.autobridge.ui.AutoBridgeDesign.header(
        context = this,
        title = title,
        subtitle = subtitle,
        onBack = back,
        actions = action?.let {
            listOf(dev.autobridge.ui.AutoBridgeDesign.HeaderAction(it.first, it.second))
        } ?: emptyList()
        // [screenContent] already has the page's side gutter.
    ).apply { setPadding(0, 0, 0, dp(10)) }

    private fun sectionLabel(text: String) = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(COLOR_TEXT)
        typeface = AppFonts.bold()
        setPadding(0, dp(16), 0, dp(6))
    }

    private fun boldText(text: String, size: Float = 14f) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(COLOR_TEXT)
        typeface = AppFonts.bold()
    }

    private fun mutedText(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(COLOR_MUTED)
    }

    private fun addCard(container: LinearLayout, view: View, top: Int = 0) {
        container.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    private fun actionCard(title: String, primary: Boolean = false, destructive: Boolean = false, onClick: () -> Unit): View {
        return TextView(this).apply {
            text = title
            gravity = Gravity.CENTER
            textSize = 14f
            typeface = AppFonts.bold()
            val bg = when {
                primary -> COLOR_ACCENT
                destructive -> DesignTokens.Phone.DESTRUCTIVE
                else -> COLOR_SURFACE
            }
            val txtColor = when {
                primary -> ThemeHolder.palette.onAccent
                destructive -> Color.WHITE
                else -> COLOR_TEXT
            }
            setTextColor(txtColor)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedBackground(bg, if (primary || destructive) bg else COLOR_BORDER)
            setOnClickListener { onClick() }
        }
    }

    private fun settingRow(title: String, subtitle: String, value: String, onClick: (() -> Unit)? = null): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = roundedBackground(COLOR_SURFACE, COLOR_BORDER)

            val textLayout = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            textLayout.addView(boldText(title, 14f))
            textLayout.addView(mutedText(subtitle))
            addView(textLayout, LinearLayout.LayoutParams(0, -2, 1f))

            addView(TextView(context).apply {
                text = value
                textSize = 13f
                setTextColor(COLOR_ACCENT)
                typeface = AppFonts.bold()
            })

            if (onClick != null) {
                setOnClickListener { onClick() }
            }
        }
    }

    private fun settingSwitchRow(title: String, subtitle: String, checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = roundedBackground(COLOR_SURFACE, COLOR_BORDER)

            val textLayout = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            textLayout.addView(boldText(title, 14f))
            textLayout.addView(mutedText(subtitle))
            addView(textLayout, LinearLayout.LayoutParams(0, -2, 1f))

            val switchView = Switch(context).apply {
                dev.autobridge.ui.SettingsUi.tintSwitch(this)
                if (!enabled) alpha = 0.5f
                isChecked = checked
                isEnabled = enabled
                setOnCheckedChangeListener { _, isChecked -> onCheckedChange(isChecked) }
            }
            addView(switchView)
        }
    }

    /**
     * One row of the Applications picker.
     *
     * Deliberately compact: a 36dp icon in a ~56dp row shows roughly twice as many apps per screen
     * as the previous 40dp icon with card-sized padding, which only fit seven. The star is a
     * separate target from the row, so adding a Quick App no longer requires opening the app's
     * profile screen and coming back.
     */
    private fun appListRow(app: InstalledApp, isQuickApp: Boolean, onToggleQuick: () -> Unit): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(6), dp(8))
            background = roundedBackground(COLOR_SURFACE, COLOR_BORDER)
            addView(appIconView(app, dp(36)), LinearLayout.LayoutParams(dp(36), dp(36)))

            val textColumn = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(8), 0)
            }
            textColumn.addView(TextView(context).apply {
                text = app.label
                textSize = 15f
                setTextColor(COLOR_TEXT)
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            if (isQuickApp) {
                textColumn.addView(TextView(context).apply {
                    text = getString(R.string.favorite)
                    textSize = 13f
                    setTextColor(COLOR_ACCENT)
                })
            }
            addView(textColumn, LinearLayout.LayoutParams(0, -2, 1f))

            // Its own touch target, so tapping the star never opens the profile screen by accident.
            addView(dev.autobridge.ui.GlyphIcons.IconTextView(context).apply {
                text = if (isQuickApp) "★" else "☆"
                textSize = 18f
                gravity = Gravity.CENTER
                setTextColor(if (isQuickApp) COLOR_ACCENT else COLOR_MUTED)
                contentDescription = if (isQuickApp) getString(R.string.favorite_remove) else getString(R.string.favorite_add)
                isClickable = true
                isFocusable = true
                setOnClickListener { onToggleQuick() }
            }, LinearLayout.LayoutParams(dp(44), dp(44)))

            setOnClickListener {
                selectedApp = app
                showPhoneScreen(PhoneScreen.PROFILE)
            }
        }
    }

    private fun renderAppGrid(container: LinearLayout) {
        container.removeAllViews()
        val installedApps = InstalledAppRepository.listLaunchableApps(this)
        QuickAppsStore.syncFavorites(this, installedApps)
        val quickPackages = QuickAppsStore.enabledInstalledApps(this, installedApps)
            .map { it.packageName }
            .toSet()
        val filtered = AppListFilter.apply(installedApps, quickPackages, appsFavoritesOnly, appSearchQuery)
        if (filtered.isEmpty()) {
            container.addView(
                mutedText(
                    getString(
                        AppListFilter.emptyMessage(appsFavoritesOnly, appSearchQuery, quickPackages.isNotEmpty()),
                        appSearchQuery.trim()
                    )
                ),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) }
            )
            return
        }
        filtered.forEach { app ->
            val isQuickApp = app.packageName in quickPackages
            container.addView(
                appListRow(app, isQuickApp) {
                    QuickAppsStore.setEnabled(this, app, !isQuickApp)
                    Toast.makeText(
                        this,
                        getString(
                            if (isQuickApp) R.string.profiles_removed_from_favorites
                            else R.string.profiles_added_to_favorites
                        ),
                        Toast.LENGTH_SHORT
                    ).show()
                    renderAppGrid(container)
                    appsFilterRefresh?.invoke()
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) }
            )
        }
    }

    /**
     * Quick Apps / All apps chips. The selected one used to differ only by a slightly lighter
     * surface, which is not a legible selected state; it is now a filled accent pill, matching the
     * segmented control on the Remote screen.
     */
    private fun styleFilter(view: TextView, title: String, active: Boolean) {
        view.apply {
            text = title
            gravity = Gravity.CENTER
            textSize = 13f
            setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (active) dev.autobridge.ui.AutoBridgeDesign.INK else COLOR_MUTED)
            background = dev.autobridge.ui.AutoBridgeDesign.surface(
                this@MainActivity,
                if (active) COLOR_ACCENT else COLOR_SURFACE,
                18,
                if (active) COLOR_ACCENT else COLOR_BORDER
            )
            setPadding(0, dp(8), 0, dp(8))
        }
    }

    private fun appIconView(app: InstalledApp, sizePx: Int): View {
        val drawable = runCatching {
            packageManager.getApplicationIcon(app.packageName)
        }.getOrNull() ?: getDrawable(android.R.drawable.sym_def_app_icon)
        return ImageView(this).apply {
            setImageDrawable(drawable)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = app.label
        }
    }

    private fun roundedBackground(fillColor: Int, strokeColor: Int): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }
    }

    private fun dp(valDp: Int): Int = (valDp * resources.displayMetrics.density).toInt()

    private fun requestScreenCapture() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
    }

    private fun browserScreenIntent(): Intent =
        Intent(this, dev.autobridge.browser.BrowserActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }

    private fun openBrowserOnCar() {
        startActivity(browserScreenIntent())
    }

    /** Launches the phone browser and immediately opens its settings sheet. */
    private fun openBrowserSettings() {
        startActivity(
            browserScreenIntent().putExtra(
                dev.autobridge.browser.BrowserActivity.EXTRA_OPEN_SETTINGS, true
            )
        )
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VOICE_SEARCH) {
            val spoken = data?.getStringArrayListExtra(
                android.speech.RecognizerIntent.EXTRA_RESULTS
            )?.firstOrNull()?.trim().orEmpty()
            if (resultCode == Activity.RESULT_OK && spoken.isNotEmpty()) {
                voiceSession.handleTranscript(spoken)
            }
            return
        }
        if (requestCode == REQUEST_CAPTURE) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                ProjectionService.start(this, resultCode, data)
                Toast.makeText(this, getString(R.string.mirror_started), Toast.LENGTH_SHORT).show()
                if (pendingEntertainmentLaunch) {
                    pendingEntertainmentLaunch = false
                    startActivity(browserScreenIntent())
                }
            } else {
                pendingEntertainmentLaunch = false
                Toast.makeText(this, getString(R.string.mirror_capture_denied), Toast.LENGTH_SHORT)
                    .show()
            }
        }
    }

    private fun refreshStatus() {
        debugStateView?.text = debugStateText()
        developerLogView?.text = StructuredLog.format(limit = 30).ifEmpty { getString(R.string.diag_no_log) }
        developerMirrorEventsView?.text = MirrorDiagnostics.format(limit = 30).ifEmpty { getString(R.string.diag_no_mirror_events) }
    }

    /**
     * Copies the current app log + mirror event ring to the clipboard, so it can be pasted
     * somewhere to diagnose "opens but gets stuck" without needing `adb logcat` on the car/DHU.
     */
    /** Newest crash report, or a line saying there is none. Shown in Developer Tools. */
    private fun crashReportSummary(): String {
        val count = CrashReportStore.reportCount(this)
        val latest = CrashReportStore.latestReport(this)
            ?: return getString(R.string.diag_no_crash)
        return getString(R.string.diag_crash_stored, count) + "\n\n" + latest
    }

    /**
     * Sends the crash report and session log as plain text. Text rather than a file attachment so
     * it needs no FileProvider and lands in any chat app the user already has.
     */
    private fun shareDiagnostics() {
        val text = CrashReportStore.shareText(this)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "AutoBridge diagnostics")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.diag_share))) }
            .onFailure {
                Toast.makeText(this, getString(R.string.diag_no_share_target), Toast.LENGTH_SHORT)
                    .show()
            }
    }

    private fun copyDiagnosticsToClipboard() {
        val runtime = RuntimeContextStore.context.value
        val text = buildString {
            appendLine("=== AutoBridge diagnostics ===")
            appendLine("Mode: ${runtime.mode.name}  Environment: ${runtime.environment.name}")
            appendLine("Android Auto connected: ${runtime.connected}")
            appendLine("Pipeline: ${ScreenOffController.pipelineMode.name}")
            appendLine("Mirroring: ${MirrorCoordinator.isMirroring}")
            appendLine()
            appendLine("--- App log ---")
            appendLine(StructuredLog.format(limit = 60).ifEmpty { getString(R.string.diag_no_log) })
            appendLine()
            appendLine("--- Mirror events ---")
            appendLine(MirrorDiagnostics.format(limit = 60).ifEmpty { getString(R.string.diag_no_mirror_events) })
        }
        val manager = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        if (manager == null) {
            Toast.makeText(this, getString(R.string.diag_clipboard_unavailable), Toast.LENGTH_SHORT)
                .show()
            return
        }
        manager.setPrimaryClip(android.content.ClipData.newPlainText("AutoBridge diagnostics", text))
        Toast.makeText(this, getString(R.string.diag_copied), Toast.LENGTH_SHORT).show()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            }
        }
    }

    private fun cycleProfileScale(pkg: String, id: String) = cycleProfile(pkg, id, AppProfileCycle::nextScale)
    private fun cycleProfileResolution(pkg: String, id: String) = cycleProfile(pkg, id, AppProfileCycle::nextResolution)
    private fun cycleProfileFps(pkg: String, id: String) = cycleProfile(pkg, id, AppProfileCycle::nextFps)
    private fun cycleProfileAudio(pkg: String, id: String) = cycleProfile(pkg, id, AppProfileCycle::nextAudio)

    /** Saves the next value and redraws, so the row shows what was stored. */
    private fun cycleProfile(pkg: String, id: String, next: (AppProfile) -> AppProfile) {
        PerAppProfileStore.save(this, next(PerAppProfileStore.profile(this, pkg, id)))
        showPhoneScreen(PhoneScreen.PROFILE)
    }
    private fun performanceLevelLabel(): String = getString(
        when (dev.autobridge.display.PerformanceMode.level) {
            dev.autobridge.display.PerformancePolicy.Level.NORMAL -> R.string.performance_level_normal
            dev.autobridge.display.PerformancePolicy.Level.REDUCED -> R.string.performance_level_reduced
            dev.autobridge.display.PerformancePolicy.Level.LOW -> R.string.performance_level_low
        }
    )

    private fun frameRateSubtitle(): String = getString(
        if (ScreenOffController.pipelineMode == ScreenOffController.PipelineMode.SELF_DRAWN) {
            R.string.mirror_frame_rate_self_drawn
        } else {
            R.string.mirror_frame_rate_auto_mirror
        }
    )

    /** The measured rate when the self-drawn renderer has frames; AUTO_MIRROR has no app-observable FPS. */
    private fun frameRateValue(): String {
        val stats = MirrorDiagnostics.frameStats()
        val selfDrawn = ScreenOffController.pipelineMode == ScreenOffController.PipelineMode.SELF_DRAWN
        return if (selfDrawn && stats.rendered > 0) {
            "%.1f FPS".format(stats.measuredFps)
        } else {
            getString(R.string.profiles_fps_system)
        }
    }

    /**
     * Switches between the OS zero-copy AUTO_MIRROR renderer and the app-owned SELF_DRAWN renderer.
     * SELF_DRAWN is the only pipeline that can rotate/scale the car image on its own, so the phone
     * panel is never rotated. The pipeline can only change while no projection is running.
     */
    private fun cyclePipelineMode() {
        if (MirrorCoordinator.isProjectionReady) {
            Toast.makeText(
                this,
                getString(R.string.mirror_stop_before_renderer),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val next = when (ScreenOffController.pipelineMode) {
            ScreenOffController.PipelineMode.AUTO_MIRROR -> ScreenOffController.PipelineMode.SELF_DRAWN
            ScreenOffController.PipelineMode.SELF_DRAWN,
            ScreenOffController.PipelineMode.OWN_CONTENT -> ScreenOffController.PipelineMode.AUTO_MIRROR
        }
        if (!MirrorCoordinator.setPipelineMode(next)) {
            Toast.makeText(
                this,
                getString(R.string.mirror_renderer_unavailable),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val hint = if (next == ScreenOffController.PipelineMode.SELF_DRAWN) {
            getString(R.string.mirror_hint_self_drawn)
        } else {
            getString(R.string.mirror_hint_auto_mirror)
        }
        Toast.makeText(this, hint, Toast.LENGTH_SHORT).show()
        showPhoneScreen(PhoneScreen.MIRROR_SETTINGS)
    }

    /**
     * Renderer-independent output rotation. Routed through [MirrorCoordinator.setRotationMode] into
     * [dev.autobridge.input.DisplayTransform] so the SELF_DRAWN [dev.autobridge.mirror.RenderPlan]
     * rotates the car pixels (and touch mapping) without touching the phone's global rotation.
     */
    private fun cycleMirrorRotation() {
        val next = when (MirrorCoordinator.activeRotationMode) {
            RotationMode.AUTO -> RotationMode.LANDSCAPE
            RotationMode.LANDSCAPE -> RotationMode.PORTRAIT
            RotationMode.PORTRAIT -> RotationMode.PHONE
            RotationMode.PHONE -> RotationMode.AUTO
        }
        MirrorCoordinator.setRotationMode(next)
        if (next != RotationMode.AUTO &&
            next != RotationMode.PHONE &&
            ScreenOffController.pipelineMode != ScreenOffController.PipelineMode.SELF_DRAWN
        ) {
            Toast.makeText(
                this,
                getString(R.string.mirror_needs_self_drawn),
                Toast.LENGTH_LONG
            ).show()
        }
        showPhoneScreen(PhoneScreen.MIRROR_SETTINGS)
    }

    private fun mirrorRotationValue(): String = when (MirrorCoordinator.activeRotationMode) {
        RotationMode.AUTO -> getString(R.string.mirror_rotation_auto)
        RotationMode.PHONE -> getString(R.string.mirror_rotation_phone)
        RotationMode.PORTRAIT -> getString(R.string.mirror_rotation_portrait)
        RotationMode.LANDSCAPE -> getString(R.string.mirror_rotation_landscape)
    }

    private fun mirrorRotationSubtitle(): String =
        if (ScreenOffController.pipelineMode == ScreenOffController.PipelineMode.SELF_DRAWN) {
            getString(R.string.mirror_rotation_car_only)
        } else {
            getString(R.string.mirror_rotation_needs_self_drawn)
        }

    /**
     * Scale-mode picker for the SELF_DRAWN renderer. AUTO_MIRROR is an OS-owned FIT path, so the
     * chips only take effect once SELF_DRAWN is active; the coordinator keeps input aligned.
     */
    private fun scaleModeOptions(): View {
        val selfDrawn = ScreenOffController.pipelineMode == ScreenOffController.PipelineMode.SELF_DRAWN
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = roundedBackground(COLOR_SURFACE, COLOR_BORDER)
        }
        row.addView(boldText(getString(R.string.mirror_scale_mode), 14f))
        row.addView(
            mutedText(
                if (selfDrawn) {
                    getString(R.string.mirror_scale_applied)
                } else {
                    getString(R.string.mirror_scale_fit_only)
                }
            )
        )
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val active = MirrorCoordinator.requestedScale
        ScaleMode.entries.forEach { mode ->
            val chip = TextView(this).apply {
                text = getString(scaleModeLabel(mode))
                maxLines = 1
                gravity = Gravity.CENTER
                textSize = 13f
                setTextColor(if (mode == active) ThemeHolder.palette.onAccent else COLOR_TEXT)
                typeface = AppFonts.bold()
                background = roundedBackground(
                    if (mode == active) COLOR_ACCENT else COLOR_SURFACE,
                    if (mode == active) COLOR_ACCENT else COLOR_BORDER
                )
                setPadding(dp(6), dp(10), dp(6), dp(10))
                setOnClickListener { onScaleModeChipClicked(mode, selfDrawn) }
            }
            chips.addView(
                chip,
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = if (mode == ScaleMode.FIT) 0 else dp(6) }
            )
        }
        row.addView(chips)
        return row
    }

    private fun scaleModeLabel(mode: ScaleMode): Int = when (mode) {
        ScaleMode.FIT -> R.string.mirror_scale_fit
        ScaleMode.FILL -> R.string.mirror_scale_fill
        ScaleMode.STRETCH -> R.string.mirror_scale_stretch
        ScaleMode.ONE_TO_ONE -> R.string.mirror_scale_one_to_one
    }

    private fun onScaleModeChipClicked(mode: ScaleMode, selfDrawn: Boolean) {
        MirrorCoordinator.setScaleMode(mode)
        if (!selfDrawn && mode != ScaleMode.FIT) {
            Toast.makeText(this, getString(R.string.mirror_scale_needs_self_drawn, getString(scaleModeLabel(mode))), Toast.LENGTH_SHORT).show()
        }
        showPhoneScreen(PhoneScreen.MIRROR_SETTINGS)
    }

    /**
     * Legacy global landscape lock. This rotates the entire phone (writes USER_ROTATION), so it is
     * kept only as a fallback for AUTO_MIRROR. The car-only path is SELF_DRAWN + mirror rotation.
     */
    private fun toggleLandscapeMirror() {
        if (!MirrorOrientationController.isEnabled &&
            !MirrorOrientationController.hasPermission(this)
        ) {
            Toast.makeText(
                this,
                getString(R.string.mirror_needs_write_settings),
                Toast.LENGTH_LONG
            ).show()
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    android.net.Uri.parse("package:$packageName")
                )
            )
            return
        }
        val enable = !MirrorOrientationController.isEnabled
        if (!MirrorOrientationController.setEnabled(this, enable)) {
            Toast.makeText(
                this,
                getString(R.string.mirror_landscape_failed),
                Toast.LENGTH_LONG
            ).show()
        } else if (enable) {
            Toast.makeText(
                this,
                getString(R.string.mirror_global_lock_warning),
                Toast.LENGTH_LONG
            ).show()
        }
        showPhoneScreen(PhoneScreen.MIRROR_SETTINGS)
    }
    private fun headUnitProfileSubtitle(): String = getString(
        if (dev.autobridge.profile.ActiveCarProfile.verified) R.string.mirror_head_unit_profile_measured
        else R.string.mirror_head_unit_profile_placeholder
    )


    /** Only the sideload builds carry the ADB helper. */
    private fun adbHelperIntent(): Intent? =
        Intent().setClassName(this, "dev.autobridge.projection.AdbHelperActivity")
            .takeIf { it.resolveActivity(packageManager) != null }

    private fun screenOffBehaviorValue(): String = getString(
        when {
            ScreenOffController.pipelineMode == ScreenOffController.PipelineMode.OWN_CONTENT ->
                R.string.mirror_screen_off_unavailable
            MirrorSettings.screenOffOnAutoDim && ScreenOffController.panelOffAvailable() ->
                R.string.mirror_screen_off_panel_off
            ScreenOffController.survivesScreenOff() -> R.string.mirror_screen_off_continues
            else -> R.string.mirror_screen_off_not_guaranteed
        }
    )

    /** Turning it off always goes through, so a setting stored while Shizuku was up can be cleared later. */
    private fun onPanelOffToggled(enabled: Boolean) {
        if (enabled && !ScreenOffController.panelOffAvailable()) {
            Toast.makeText(this, getString(R.string.mirror_panel_off_not_available), Toast.LENGTH_LONG).show()
            showPhoneScreen(PhoneScreen.MIRROR_SETTINGS, force = true)
            return
        }
        SettingsStore.persistScreenOffOnAutoDim(this, enabled)
        ProjectionService.refreshScreenPowerPolicy(this)
        showPhoneScreen(PhoneScreen.MIRROR_SETTINGS, force = true)
    }
    /**
     * Turns the privileged pointer sink on or off, and says why when it cannot be turned on.
     *
     * The switch is drawn enabled while the setting is already on, so a user who turned it on when
     * Shizuku was connected can always turn it off again; that is the one case where this runs with
     * the backend unavailable, and turning OFF must still be allowed to go through.
     */
    private fun onRealTouchToggled(enabled: Boolean) {
        if (enabled && !ShizukuInputBackend.isRealTouchAvailable) {
            Toast.makeText(this, getString(R.string.input_real_touch_unavailable), Toast.LENGTH_LONG).show()
            // Redraw so the switch snaps back to off rather than sitting on a state nothing stored.
            showPhoneScreen(PhoneScreen.INPUT_TOUCH, force = true)
            return
        }
        SettingsStore.persistRealTouchEnabled(this, enabled)
        showPhoneScreen(PhoneScreen.INPUT_TOUCH, force = true)
    }

    /** What is actually carrying touches right now - Shizuku, the accessibility service, neither. */
    private fun inputBackendLabel() = TouchRouter.activeBackendLabel(this)
    /**
     * The accessibility service is how a tap on the car display becomes a tap on this phone, and
     * Play treats that use of the API as one the user must understand before granting. So the
     * explanation comes first and Android's accessibility settings open only if the user goes on.
     */
    private fun openTouchSettings() {
        PermissionDisclosure.show(
            this,
            R.string.a11y_disclosure_title,
            R.string.a11y_disclosure_body
        ) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }
    private fun shizukuTouchCard(): View? = null
    private fun autoDimLabel(): String = MirrorSettings.autoDimDelay.seconds.let {
        if (it == 0) getString(R.string.media_off) else getString(R.string.mirror_auto_dim_seconds, it)
    }

    private fun cycleAutoDimDelay() {
        SettingsStore.persistAutoDimDelay(this, MirrorSettings.autoDimDelay.next())
        ProjectionService.refreshScreenPowerPolicy(this)
        showPhoneScreen(PhoneScreen.MIRROR_SETTINGS, force = true)
    }
}
