package dev.autobridge.ui

import android.view.View
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.autobridge.R
import dev.autobridge.design.HomeLayout
import dev.autobridge.design.ThemeResolver
import dev.autobridge.design.Wallpaper
import dev.autobridge.input.ShizukuInputBackend
import dev.autobridge.mycar.MyCarLine
import dev.autobridge.remote.CommandHistoryStore
import dev.autobridge.settings.AppearanceStore
import dev.autobridge.ui.home.ClassicGrid
import dev.autobridge.ui.home.CompactList
import dev.autobridge.ui.home.HomeConnectionCard
import dev.autobridge.ui.home.HomeEntry
import dev.autobridge.ui.home.HomeLook
import dev.autobridge.ui.home.HomeNowPlayingHero
import dev.autobridge.ui.home.HomeRadioCard
import dev.autobridge.ui.home.HomeRecentRow
import dev.autobridge.ui.home.HomeResultBanner
import dev.autobridge.ui.home.HomeSectionHeader
import dev.autobridge.ui.home.HomeSendField
import dev.autobridge.ui.home.HomeWallpaper
import dev.autobridge.ui.home.QuickLaunch
import dev.autobridge.ui.appearance.WallDevice
import dev.autobridge.ui.appearance.WallpaperDrawable
import dev.autobridge.ui.appearance.WallpaperPhoto
import dev.autobridge.ui.home.homeCard
import dev.autobridge.ui.home.rememberHomeLook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** One Quick Launch tile as the view layer needs it. */
data class HomeTileUi(val title: String, val icon: Int, val accent: Int, val onClick: () -> Unit)

/**
 * Home's radio card: the station on the air when [live], else the one listened to last.
 * [song] is the song and artist when the stream names them; [logo] is null until it has loaded.
 */
data class ResumeRadioUi(
    val station: String,
    val logo: android.graphics.Bitmap? = null,
    val live: Boolean = false,
    val playing: Boolean = false,
    val song: String? = null
)

/**
 * Body of the phone Home (below the AutoBridge header, above the mini player), in the layout
 * chosen under Settings > Appearance > Home layout:
 *
 * - Dashboard: the car's remote - a slim now-playing card, small icons to play from, then rows for the car;
 * - Classic grid: every place as a tile, three columns (two at 130% text and up);
 * - Compact: one card of rows, with the bottom mini player.
 *
 * Every layout keeps the Android Auto card on top, then Send to Car with its result and Recent
 * sends (beside them on a wide window). [tiles] are MainActivity's six Quick Launch tiles in [PhoneHomeLayout.Tile] order; Mirror,
 * My Car and Displays come from [onMirror], [onOpenConnection] and [onBridgeDuo].
 *
 * Send to Car is the one command path ([submitCommand]), and Recent is read from
 * [CommandHistoryStore], the single command history. The chosen wallpaper is painted behind the
 * whole Home page, header included.
 */
@Composable
fun HomeDashboard(
    tiles: List<HomeTileUi>,
    onOpenConnection: () -> Unit,
    /** The Android Auto card's own destination (car setup); the My Car tile keeps [onOpenConnection]. */
    onOpenAndroidAuto: () -> Unit = onOpenConnection,
    onEditQuickLaunch: () -> Unit,
    onOpenController: () -> Unit,
    onMirror: () -> Unit,
    onBridgeDuo: (() -> Unit)?,
    /** The Streaming card: opens the Streaming page. */
    onStreaming: () -> Unit = {},
    /** The Map tile: the map with destination search. */
    onOpenMap: () -> Unit = {},
    /** The Gauges tile: the live gauges. */
    onOpenGauges: () -> Unit = {},
    /** Dashboard's row for the mirror and the phone's screen. */
    onDisplaySettings: () -> Unit = {},
    /** Dashboard's row that connects the ADB helper; null in a build without it. */
    onAdbHelper: (() -> Unit)? = null,
    /** A newer release's version name when one was found; null hides the update card. */
    updateVersion: String? = null,
    onOpenUpdate: () -> Unit = {},
    onDismissUpdate: () -> Unit = {},
    /** The radio card's station; null when none was ever played. */
    resumeRadio: ResumeRadioUi? = null,
    /** The card: opens the radio player (starting the last station when nothing is on). */
    onOpenRadio: () -> Unit = {},
    /** The card's round button: pause/resume what is on, or play the last station. */
    onToggleRadio: () -> Unit = {}
) {
    val look = rememberHomeLook()
    val history by CommandHistoryStore.entries.collectAsState()
    val lastResult = rememberLastCommandResult()
    var lastSubmittedText by remember { mutableStateOf("") }
    val recents = PhoneHomeLayout.recentSends(history)
    val entries = homeEntries(tiles, resumeRadio, rememberMyCarLine(), onOpenConnection, onMirror, onBridgeDuo, onStreaming, onOpenMap, onOpenGauges)
    val displays = onBridgeDuo != null
    val layout = look.spec.homeLayout

    HomeWallpaperBehindPage(look)

    val quickLaunchLabel = stringResource(R.string.home_quick_launch)
    val editLabel = stringResource(R.string.home_quick_launch_edit)

    val wide = LocalConfiguration.current.screenWidthDp >= AutoBridgeDesign.WIDE_DP

    val connection: @Composable () -> Unit = {
        if (updateVersion != null) UpdateCard(look, updateVersion, onOpenUpdate, onDismissUpdate)
        HomeConnectionCard(look, onOpen = onOpenAndroidAuto, onMirror = onMirror, onBridgeDuo = onBridgeDuo)
    }
    val playing: @Composable () -> Unit = {
        when (layout) {
            HomeLayout.DASHBOARD -> {
                HomeNowPlayingHero(
                    look,
                    radio = resumeRadio,
                    onOpenRadio = onOpenRadio,
                    onToggleRadio = onToggleRadio
                )
            }
            // The station on the air: the mini player leaves radio to this card.
            HomeLayout.CLASSIC, HomeLayout.COMPACT -> if (resumeRadio != null) HomeRadioCard(look, resumeRadio, onOpenRadio, onToggleRadio)
        }
    }
    val places: @Composable () -> Unit = {
        HomeSectionHeader(look, quickLaunchLabel, editLabel, onEditQuickLaunch)
        when (layout) {
            HomeLayout.DASHBOARD -> {
                val quick = PhoneHomeLayout.dashboardQuickLaunch.map { entries.getValue(it) }
                QuickLaunch(look, quick, perRow = PhoneHomeLayout.quickLaunchColumns(look.fontScale))
            }
            HomeLayout.CLASSIC -> ClassicGrid(look, PhoneHomeLayout.allItems(displays).map { entries.getValue(it) })
            HomeLayout.COMPACT -> CompactList(look, PhoneHomeLayout.allItems(displays).map { entries.getValue(it) })
        }
    }
    val displaySettings = HomeEntry(
        PhoneHomeLayout.Item.MIRROR,
        stringResource(R.string.settings_display_mirror),
        stringResource(R.string.home_control_display_caption),
        R.drawable.ic_tile_mirror,
        onClick = onDisplaySettings
    )
    val adbHelper = onAdbHelper?.let { connect ->
        val connected by produceState(ShizukuInputBackend.isHelperActive) {
            while (true) {
                value = ShizukuInputBackend.isHelperActive
                delay(HELPER_REFRESH_MS)
            }
        }
        HomeEntry(
            PhoneHomeLayout.Item.DISPLAYS,
            stringResource(R.string.adb_helper_title),
            stringResource(if (connected) R.string.home_adb_helper_on else R.string.home_adb_helper_off),
            R.drawable.ic_tile_touch,
            onClick = connect
        )
    }
    val controls: @Composable () -> Unit = {
        if (layout == HomeLayout.DASHBOARD) {
            HomeSectionHeader(look, stringResource(R.string.home_control_car))
            CompactList(look, PhoneHomeLayout.dashboardControls.map { entries.getValue(it) } + listOfNotNull(displaySettings, adbHelper))
        }
    }
    // Sending is what the phone is picked up for, so it sits right under the car it sends to.
    val send: @Composable () -> Unit = {
        // The full controller (queue, recents, favorites, transport) is one tap away; the field
        // stays because one-shot sending is the common case and should not need a navigation step.
        HomeSectionHeader(look, stringResource(R.string.home_send_to_car), stringResource(R.string.home_open_controller), onOpenController)
        HomeSendField(look, stringResource(R.string.home_send_placeholder)) { lastSubmittedText = it }
        lastResult.value?.let {
            HomeResultBanner(look, it, onRetry = { submitCommand(lastSubmittedText) }, onOpenConnection = onOpenConnection)
        }
        if (recents.isNotEmpty()) {
            HomeRecentRow(look, recents)
        }
    }

    val gap = Arrangement.spacedBy(12.dp)
    val page = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 12.dp)
    if (wide) {
        Row(page, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = gap) { connection(); playing(); controls() }
            Column(Modifier.weight(1f), verticalArrangement = gap) { send(); places() }
        }
    } else {
        Column(page, verticalArrangement = gap) {
            // By how often it is reached for in the car: connect and mirror, send, what is on, what to
            // open next. The car's pages and the one-time setup close the page.
            connection()
            send()
            playing()
            places()
            controls()
        }
    }
}

/** [MyCarLine] while Home is in front: the stores once per visit, the adapter's readings as they come. */
@Composable
private fun rememberMyCarLine(): MyCarLine? {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var line by remember { mutableStateOf<MyCarLine?>(null) }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val stored = withContext(Dispatchers.IO) { MyCarLine.stored(context) }
            while (true) {
                line = MyCarLine.choose(stored, MyCarLine.live(context))
                delay(MY_CAR_REFRESH_MS)
            }
        }
    }
    return line
}

/** A number to glance at, not a dial: the gauges page is where the readings are live. */
private const val MY_CAR_REFRESH_MS = 3_000L
private const val HELPER_REFRESH_MS = 1_000L

/**
 * Every [PhoneHomeLayout.Item] with its title, caption, icon and action. MainActivity builds
 * [tiles] from [PhoneHomeLayout.Tile.entries], so they pair up by position.
 */
@Composable
private fun homeEntries(
    tiles: List<HomeTileUi>,
    radio: ResumeRadioUi?,
    myCar: MyCarLine?,
    onOpenConnection: () -> Unit,
    onMirror: () -> Unit,
    onBridgeDuo: (() -> Unit)?,
    onStreaming: () -> Unit,
    onOpenMap: () -> Unit,
    onOpenGauges: () -> Unit
): Map<PhoneHomeLayout.Item, HomeEntry> {
    val captions = mapOf(
        PhoneHomeLayout.Item.STREAMING to stringResource(R.string.home_v2_caption_streaming),
        PhoneHomeLayout.Item.BROWSER to stringResource(R.string.home_v2_caption_browser),
        PhoneHomeLayout.Item.MUSIC to stringResource(R.string.home_v2_caption_music),
        PhoneHomeLayout.Item.RADIO to (radio?.station ?: stringResource(R.string.home_v2_caption_radio)),
        PhoneHomeLayout.Item.TV to stringResource(R.string.home_v2_caption_tv),
        PhoneHomeLayout.Item.YOUTUBE to stringResource(R.string.home_v2_caption_youtube),
        PhoneHomeLayout.Item.MIRROR to stringResource(R.string.home_v2_caption_mirror),
        PhoneHomeLayout.Item.MY_CAR to (myCar?.text ?: stringResource(R.string.home_v2_caption_my_car)),
        PhoneHomeLayout.Item.DISPLAYS to stringResource(R.string.home_v2_caption_displays),
        PhoneHomeLayout.Item.MAP to stringResource(R.string.section_map_caption),
        PhoneHomeLayout.Item.GAUGES to stringResource(R.string.section_gauges_caption),
        PhoneHomeLayout.Item.MORE to stringResource(R.string.home_v2_caption_more)
    )
    val map = LinkedHashMap<PhoneHomeLayout.Item, HomeEntry>()
    PhoneHomeLayout.Tile.entries.zip(tiles).forEach { (tile, ui) ->
        val item = PhoneHomeLayout.itemFor(tile)
        map[item] = HomeEntry(item, ui.title, captions.getValue(item), ui.icon, onClick = ui.onClick)
    }
    fun extra(item: PhoneHomeLayout.Item, title: String, icon: Int, onClick: () -> Unit) {
        map[item] = HomeEntry(item, title, captions.getValue(item), icon, if (item == PhoneHomeLayout.Item.MY_CAR) myCar?.tone else null, onClick)
    }
    extra(PhoneHomeLayout.Item.STREAMING, stringResource(R.string.section_streaming), R.drawable.ic_tile_streaming, onStreaming)
    extra(PhoneHomeLayout.Item.MIRROR, stringResource(R.string.home_mirror_action), R.drawable.ic_tile_mirror, onMirror)
    extra(PhoneHomeLayout.Item.MY_CAR, stringResource(R.string.settings_car_connection), R.drawable.ic_tile_car, onOpenConnection)
    extra(PhoneHomeLayout.Item.DISPLAYS, stringResource(R.string.home_bridge_duo_action), R.drawable.ic_browser_split, onBridgeDuo ?: onMirror)
    extra(PhoneHomeLayout.Item.MAP, stringResource(R.string.section_map), R.drawable.ic_menu_map, onOpenMap)
    extra(PhoneHomeLayout.Item.GAUGES, stringResource(R.string.section_gauges), R.drawable.ic_tile_gauge, onOpenGauges)
    return map
}

/**
 * Paints the wallpaper (Settings > Appearance > Wallpaper, with its dim) on the Home page's root
 * view, so it sits behind the header and the mini player too. The page is rebuilt for every
 * screen, so no other screen inherits it. "Your photo" is read off the main thread and falls back
 * to the plain background when the file is missing or unreadable.
 */
@Composable
private fun HomeWallpaperBehindPage(look: HomeLook) {
    val view = LocalView.current
    val context = LocalContext.current
    LaunchedEffect(look.spec, look.palette) {
        val wallpaper = HomeWallpaper.lookForPhone(look.spec, customExists = WallpaperPhoto.exists(context), light = look.palette.isLight)
        var wanted = wallpaper
        val photo = if (wallpaper.wallpaper == Wallpaper.CUSTOM) {
            withContext(Dispatchers.IO) { WallpaperPhoto.decode(context, view.resources.displayMetrics.widthPixels) }
        } else null
        if (wallpaper.wallpaper == Wallpaper.CUSTOM && photo == null) wanted = wallpaper.copy(wallpaper = Wallpaper.NONE)
        pageRoot(view)?.background = WallpaperDrawable(
            look = wanted,
            device = WallDevice.PHONE,
            palette = look.palette,
            density = view.resources.displayMetrics.density,
            photo = photo
        )
    }
}

private fun pageRoot(view: View): View? {
    var current: View? = view
    while (current != null) {
        if (current.getTag(R.id.autobridge_page_root) != null) return current
        current = current.parent as? View
    }
    return null
}

/** "Version X is available": opens the update dialog; ✕ hides it for that release. */
@Composable
private fun UpdateCard(look: HomeLook, version: String, onOpen: () -> Unit, onDismiss: () -> Unit) {
    val dismissDescription = stringResource(R.string.home_update_dismiss)
    val soft = ThemeResolver.withAlpha(look.palette.accent, 0x24)
    Surface(
        onClick = onOpen,
        shape = look.cardShape,
        color = androidx.compose.ui.graphics.Color(soft),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(36.dp).homeCard(look, look.chipShape),
                contentAlignment = Alignment.Center
            ) { GlyphIcon("⬇", color = look.accent, fontSize = 18.sp) }
            Column(Modifier.padding(start = 12.dp).weight(1f)) {
                Text(stringResource(R.string.home_update_title, version), color = look.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Text(stringResource(R.string.home_update_caption), color = look.textSecondary, fontSize = 13.sp)
            }
            TextButton(onClick = onDismiss, modifier = Modifier.semantics { contentDescription = dismissDescription }) {
                GlyphIcon("✕", color = look.textSecondary, fontSize = 16.sp)
            }
        }
    }
}
