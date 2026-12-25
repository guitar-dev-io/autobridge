package dev.autobridge.duoscreen

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.Surface
import dev.autobridge.car.DuoSessionState
import dev.autobridge.design.CarLook
import dev.autobridge.logging.StructuredLog
import dev.autobridge.power.CarScreenPower
import android.graphics.Bitmap
import android.graphics.Canvas
import dev.autobridge.duoscreen.chrome.ChromeFrame
import dev.autobridge.duoscreen.chrome.ChromeLabels
import dev.autobridge.duoscreen.chrome.ChromeTarget
import dev.autobridge.duoscreen.chrome.DuoScreenChrome
import dev.autobridge.duoscreen.chrome.DuoScreenChromeRenderer
import dev.autobridge.duoscreen.chrome.PaneApp
import dev.autobridge.duoscreen.chrome.SetupNotice
import dev.autobridge.duoscreen.chrome.BlockedPaneNotice
import dev.autobridge.duoscreen.input.DuoScreenInputPort
import dev.autobridge.duoscreen.input.DuoScreenInputRouter
import dev.autobridge.duoscreen.input.DuoScreenTouchController
import dev.autobridge.duoscreen.layout.DuoScreenLayout
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Bounds
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Rect
import dev.autobridge.duoscreen.layout.DuoScreenLayoutCodec
import dev.autobridge.duoscreen.layout.DuoScreenPane
import dev.autobridge.duoscreen.layout.DuoScreenPaneSet
import dev.autobridge.duoscreen.layout.DuoScreenPreset
import dev.autobridge.duoscreen.layout.DuoScreenStore
import dev.autobridge.duoscreen.render.DuoScreenCompositor
import dev.autobridge.duoscreen.render.DuoScreenDisplays
import dev.autobridge.duoscreen.render.DuoScreenResizeDebouncer
import dev.autobridge.duoscreen.source.DuoPaneSource
import dev.autobridge.duoscreen.source.DuoPaneSources
import dev.autobridge.duoscreen.system.DuoScreenLauncherResolver
import dev.autobridge.duoscreen.system.DuoScreenOps
import dev.autobridge.duoscreen.system.DuoScreenProtectedApps
import dev.autobridge.duoscreen.system.DuoScreenPrivilegedOps
import dev.autobridge.duoscreen.system.DuoScreenSelfPane

/**
 * Owns one Duo Screen session: the panes, their displays, the compositor that draws them into the
 * host's Surface, and the routing of the host's gestures into whichever pane they belong to.
 *
 * Shared by the car Screen and the on-phone development harness so both exercise the same code;
 * the only thing either of them supplies is a Surface and its size.
 */
class DuoScreenController(
    private val context: Context,
    private val ops: DuoScreenPrivilegedOps = DuoScreenOps,
    private val place: Place = Place.CAR
) : DuoScreenInputPort {
    private companion object {
        const val TAG = "AutoBridgeDuoCtl"
        /** Narrower or shorter than this, a reported visible area is a transition, not a layout. */
        const val MIN_AREA_PX = 200
        const val QUIET_PERIOD_MS = 300L
        /** How often the setup card checks whether Shizuku or root has become ready. */
        const val BACKEND_POLL_MS = 2_000L
        /** How often the chrome checks for a new car look (see [lookPoll]). */
        const val LOOK_POLL_MS = 1_000L
        /**
         * How long a seam drag must rest before the panes' displays are resized. Longer than
         * [QUIET_PERIOD_MS] because the car host sends no finger-up: a short pause mid-drag would
         * otherwise resize both displays, and relayout both apps, while the seam is still moving.
         */
        const val DIVIDER_QUIET_PERIOD_MS = 700L

        /** A scroll is replayed into the pane as a short drag with this many interpolated moves. */
        /**
         * A drag built from the host's scrolls is let go this long after the last one. Long enough
         * to bridge the gap between two scroll callbacks of one swipe; long enough too that the
         * app's velocity tracker sees the finger at rest, so letting go does not throw a fling.
         */
        const val DRAG_IDLE_MS = 150L

        /** How close to a display edge a drag may get before it is lifted and started again. */
        const val DRAG_EDGE_MARGIN = 8

        const val INPUT_THREAD_NAME = "AutoBridgeDuoInput"

        const val GESTURE_LOG_INTERVAL_MS = 1_000L

        /** How long a tapped bar control shows as pressed. */
        const val PRESS_FLASH_MS = 150L

        /** The seam's toolbar closes itself after this long without a tap on it or a seam drag. */
        const val TOOLBAR_HIDE_MS = 4_000L

        /** The quick rail stays open this long after the last tap on it. */
        const val RAIL_HIDE_MS = 6_000L

        /** Baseline dpi for dp: the car's own density decides every size on the bar. */
        const val BASELINE_DPI = 160f

        /** App icons on the Arrange cards are decoded once at this size and kept. */
        const val ICON_PX = 128

        /**
         * When, after a session starts or comes back, each pane is checked for an app that is not
         * showing (see [settleCheck]). Spread out because the phone is often still locked, or
         * Shizuku still starting, in the first seconds after the car is switched on.
         */
        val SETTLE_CHECK_MS = longArrayOf(2_500L, 6_000L, 12_000L, 25_000L)

        /** A pane is relaunched by [settleCheck] at most this many times per round. */
        const val SETTLE_MAX_RELAUNCHES = 3
    }

    /**
     * Where the session is shown. On the phone's own screen it is not a car session: it must not
     * put the phone's panel to sleep or hold back the media card, and its panes' displays are kept
     * apart from a car session's, which may start while it is open.
     */
    enum class Place(internal val firstDisplayKey: Int) { CAR(0), PHONE(1_000) }

    private fun displayKey(paneId: Int): Int = place.firstDisplayKey + paneId

    private fun announceSession() {
        if (place != Place.CAR) return
        CarScreenPower.sessionStarted(context)
        DuoSessionState.sessionStarted()
    }

    private fun carInput() {
        if (place == Place.CAR) CarScreenPower.carInput()
    }

    /** The live sources, by pane; an ordinary app pane has none. */
    private val sources = HashMap<Int, DuoPaneSource>()
    private val sourceNotices = HashMap<Int, DuoPaneSource.Notice>()

    /** Size of each source's picture, for mapping touches back into it. */
    private val sourceSizes = HashMap<Int, Pair<Int, Int>>()

    /** What the car screen has to do for the drawn controls that it alone can: toasts and screens. */
    interface ChromeListener {
        fun onPresetChanged(preset: DuoScreenPreset) {}
        fun onChangeAppRequested(paneId: Int) {}

        /** The rail's keyboard: the car screen opens a keyboard and hands the text to [typeText]. */
        fun onKeyboardRequested(paneId: Int) {}
    }

    var chromeListener: ChromeListener? = null

    private val chromeRenderer = DuoScreenChromeRenderer()

    /** The chrome as last laid out, for hit-testing taps against what is on screen. */
    private var chrome: DuoScreenChrome? = null
    private var pressedChrome: ChromeTarget? = null

    /** The seam's toolbar is open (normal mode only); see [DuoScreenChrome]. */
    private var toolbarOpen = false
    private val hideToolbar = Runnable { closeToolbar() }

    /** The quick rail on the side of the surface is open; it closes itself after [RAIL_HIDE_MS]. */
    private var railOpen = false
    private val collapseRail = Runnable { closeRail() }
    private val appInfo = HashMap<String, PaneApp>()

    /** Panes launched with our desktop browser, so switching to or from it reopens the pane. */
    private val launchedDesktop = HashSet<Int>()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val compositor = DuoScreenCompositor()
    private val touch = DuoScreenTouchController(ops)
    private val debouncer = DuoScreenResizeDebouncer(QUIET_PERIOD_MS)
    private val pendingSizes = HashMap<Int, Rect>()

    private var router: DuoScreenInputRouter? = null

    /**
     * Where touch injection runs. Not the main thread: the car host delivers onClick/onScroll
     * there, and injection is a binder call into Shizuku which can stall on a busy pane app or a
     * wedged service — on the main thread that is the phone's UI frozen, which is what ANR'd.
     *
     * One thread, not a pool, because the events of a gesture are only meaningful in order: a
     * move that overtook its own down would be injected against a pointer that does not exist yet.
     */
    private var inputThread: HandlerThread? = null
    private var inputHandler: Handler? = null
    private var dpi = 0

    /**
     * The density the pane displays actually run at: [dpi] divided by the driver's content scale
     * (see [DuoScreenStore.CONTENT_SCALES]). Kept beside [dpi] rather than replacing it, because
     * the panel's own dpi is what a new scale has to be re-derived from.
     */
    private var paneDpi = 0
    private var running = false
    private var density = 1f
    private var sessionBounds: Bounds? = null
    private var selectedPaneId: Int? = null

    /** The host surface's size, and the part of it the car leaves visible (null: all of it). */
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var visibleArea: android.graphics.Rect? = null

    /** Where the laid-out area starts on the surface; car taps arrive in surface coordinates. */
    private var areaLeft = 0
    private var areaTop = 0

    /**
     * Whether the next [stop] is a real teardown (set by [DuoScreenHost.release] and the on-phone
     * harness) rather than [restart]'s internal rebuild. Only a real teardown clears the Duo-active
     * media gate; [restart] leaves this false so the flag stays true across a live rebuild. Read and
     * written only on the controller's calling thread, so it needs no synchronisation.
     */
    internal var tearingDown = false

    /**
     * The host's Surface, kept so the session can be rebuilt on it without waiting for the host to
     * hand it over again — which it has no reason to do when it is the *phone* settings that
     * changed. We do not own it; it is only borrowed for as long as the host says it is valid.
     */
    private var hostSurface: Surface? = null

    /** The preset the live panes were laid out from, so a settings change can tell if it moved. */
    private var appliedPreset: DuoScreenPreset? = null

    val panes: List<DuoScreenPane> get() = router?.panes?.panes.orEmpty()

    /**
     * Starts a session from the driver's own arrangement if they have one, otherwise from the
     * chosen preset ([DuoScreenStore.preset]) laid out on this surface. [fallbackPackages] fills
     * the panes only while no app has been picked for any of them. Panes whose package is null
     * stay empty (nothing is launched into them).
     */
    fun start(
        output: Surface,
        width: Int,
        height: Int,
        panelDpi: Int,
        fallbackPackages: List<String?>
    ): Boolean {
        if (resume(output, width, height, panelDpi)) {
            announceSession()
            recallVacatedPanes()
            scheduleSettleChecks("resume")
            return true
        }
        stop()
        dpi = panelDpi
        density = densityOf(panelDpi)
        surfaceWidth = width
        surfaceHeight = height
        val area = contentArea()
        val bounds = DuoScreenChrome.boundsFor(area.width(), area.height(), density)
        paneDpi = storedPaneDpi(panelDpi)
        DuoScreenStore.noteSurface(context, bounds)
        // An arrangement saved before the control bar existed tiles the surface edge to edge; it
        // would get the bar drawn over its panes, so it is laid out afresh from the preset instead.
        val restored = DuoScreenStore.restore(context, bounds)?.let { saved ->
            if (DuoScreenChrome.hasRoomForBar(saved, bounds)) saved
            else null.also { StructuredLog.i(TAG, "Saved arrangement has no room for the bar; using the preset") }
        }
        val preset = DuoScreenStore.presetPanes(context, bounds)
        val paneSet = when {
            restored != null -> DuoScreenPaneSet.of(restored)
            preset.any { it.packageName != null } -> DuoScreenPaneSet.of(preset)
            fallbackPackages.isNotEmpty() -> DuoScreenPaneSet.of(
                DuoScreenStore.preset(context).rects(fallbackPackages.size, bounds)
                    .mapIndexed { index, rect ->
                        DuoScreenPane(index, fallbackPackages[index], rect)
                    }
            )
            else -> return false
        }
        if (!compositor.attachBlocking(output, width, height)) {
            StructuredLog.e(TAG, "Compositor could not bind the host surface")
            return false
        }
        applyArea(area)
        running = true
        sessionBounds = bounds
        hostSurface = output
        appliedPreset = DuoScreenStore.preset(context)

        router = DuoScreenInputRouter(paneSet, bounds, this)
        paneSet.panes.forEach(::openPane)
        refreshChrome()
        // The panes run on untrusted VirtualDisplays, which the system stops resuming once the
        // phone sleeps or locks, so the display has to be held awake for as long as the session
        // lives. Only the panel is allowed to go dark, and only if the user asked for that; see
        // CarScreenPower. Deliberately not in detach(): a detached session's panes are still
        // running, and the keep-alive window is exactly when the driver is looking at Maps with
        // the phone untouched.
        announceSession()
        registerWakeReceiver()
        scheduleSettleChecks("start")
        StructuredLog.i(
            TAG,
            "Session started: ${paneSet.panes.size} panes on ${width}x$height" +
                if (restored != null) " (restored)" else " (${DuoScreenStore.preset(context).name})"
        )
        return true
    }

    /**
     * Re-lays the panes out as [preset] and makes it the stored choice. The displays behind them
     * resize on the same debounced path a drag uses, so this costs no more than a big drag would.
     */
    fun applyPreset(wanted: DuoScreenPreset): Boolean {
        val preset = wanted.besideSources()
        val bounds = sessionBounds ?: return false
        val active = router ?: return false
        val byId = active.panes.panes.sortedBy { it.id }
        val rects = preset.rects(byId.size, bounds)
        byId.forEachIndexed { index, pane -> active.setRect(pane.id, rects[index]) }
        // Picture-in-picture only reads as one app over another if the tiles are on top, and the
        // pane set's z-order (last = topmost) is what the compositor draws by.
        byId.drop(1).forEach { pane ->
            active.bringToFront(pane.id)
            compositor.bringToFront(pane.id)
        }
        DuoScreenStore.setPreset(context, preset)
        refreshChrome()
        StructuredLog.i(TAG, "Applied preset ${preset.name} to ${byId.size} panes")
        return true
    }

    /**
     * Picture-in-picture puts its tile on the bottom right corner, just where a projected map has its
     * copyright line, so a session showing a source goes on to the next layout instead.
     */
    private fun DuoScreenPreset.besideSources(): DuoScreenPreset =
        if (this == DuoScreenPreset.PICTURE_IN_PICTURE && DuoScreenStore.packages(context).any(DuoPaneSources::isSource)) next() else this

    /** Lays the panes back out on the stored preset, discarding a hand-made arrangement. */
    fun reapplyPreset(): Boolean {
        val preset = DuoScreenStore.preset(context)
        if (!applyPreset(preset)) return false
        appliedPreset = preset
        return true
    }

    /** Steps to the next preset and returns it, for a caller driving this from one button. */
    fun cyclePreset(): DuoScreenPreset {
        val next = DuoScreenStore.preset(context).next().besideSources()
        // Without a live session there is nothing to re-lay out, but the choice still sticks and
        // the next session starts on it.
        if (!applyPreset(next)) DuoScreenStore.setPreset(context, next) else appliedPreset = next
        return next
    }

    /**
     * The car's report of which part of the surface it leaves uncovered: a head unit can lay its
     * own cards (a media card, a map) over part of the app's surface, and panes drawn under them
     * cannot be seen or reached. The session is laid out inside this area from then on, and a live
     * one is re-fitted to it the same way a resized surface is.
     */
    fun setVisibleArea(rect: android.graphics.Rect) {
        // A sliver is a transition, not a layout to fit panes into.
        if (rect.width() < MIN_AREA_PX || rect.height() < MIN_AREA_PX) return
        if (rect == visibleArea) return
        visibleArea = android.graphics.Rect(rect)
        if (!running) return
        val active = router ?: return
        val previous = sessionBounds ?: return
        val area = contentArea()
        applyArea(area)
        val bounds = DuoScreenChrome.boundsFor(area.width(), area.height(), density)
        if (bounds == previous) return
        sessionBounds = bounds
        active.bounds = bounds
        fitPanes(active, previous, bounds)
        refreshChrome()
        StructuredLog.i(TAG, "Visible area ${area.toShortString()}: re-fitted from ${previous.width}x${previous.height}")
    }

    /**
     * Re-fits the live panes from [previous] to [bounds]. A big change of shape (the car covering
     * a third of the surface with its own card) can squeeze the gap the control bar lives in, which
     * would put the bar over the panes; the panes are then laid out afresh from the preset, as a
     * saved arrangement without room for the bar is at start.
     */
    private fun fitPanes(active: DuoScreenInputRouter, previous: Bounds, bounds: Bounds) {
        val byId = active.panes.panes.sortedBy { it.id }
        val refitted = DuoScreenLayoutCodec.refit(byId, previous, bounds)
        val fitted = if (DuoScreenChrome.hasRoomForBar(refitted, bounds)) refitted.map { it.id to it.rect }
        else DuoScreenStore.preset(context).rects(byId.size, bounds).mapIndexed { index, rect -> byId[index].id to rect }
            .also { StructuredLog.i(TAG, "Re-fitted panes left no room for the bar; laid out from the preset") }
        fitted.forEach { (id, rect) -> active.setRect(id, rect) }
    }

    /** The visible area clipped to the surface, or the whole surface when none was reported. */
    private fun contentArea(): android.graphics.Rect {
        val whole = android.graphics.Rect(0, 0, surfaceWidth, surfaceHeight)
        val visible = visibleArea ?: return whole
        val clipped = android.graphics.Rect(visible)
        return if (clipped.intersect(whole) && clipped.width() >= MIN_AREA_PX && clipped.height() >= MIN_AREA_PX) clipped else whole
    }

    private fun applyArea(area: android.graphics.Rect) {
        areaLeft = area.left
        areaTop = area.top
        compositor.setContentArea(area.left, area.top, area.width(), area.height())
    }

    /**
     * Picks the live session back up on a new host Surface instead of building a new one, which is
     * what keeps the pane apps — and whatever the driver was doing in them — alive across the host
     * taking its Surface away, and across leaving Duo Screen and coming back.
     *
     * Returns false when there is nothing to resume, and the caller starts a session from scratch.
     * A surface of a different size is still resumed: the panes are re-fitted to it, the same way
     * [DuoScreenStore.restore] re-fits a saved layout onto another panel.
     */
    private fun resume(output: Surface, width: Int, height: Int, panelDpi: Int): Boolean {
        if (!running || !compositor.hasContext) return false
        val active = router ?: return false
        val previous = sessionBounds ?: return false
        if (!compositor.attachBlocking(output, width, height)) {
            StructuredLog.w(TAG, "Could not re-bind the surface; restarting the session")
            return false
        }
        dpi = panelDpi
        density = densityOf(panelDpi)
        paneDpi = storedPaneDpi(panelDpi)
        hostSurface = output
        surfaceWidth = width
        surfaceHeight = height
        val area = contentArea()
        applyArea(area)
        val bounds = DuoScreenChrome.boundsFor(area.width(), area.height(), density)
        sessionBounds = bounds
        active.bounds = bounds
        if (bounds != previous) fitPanes(active, previous, bounds)
        sources.values.forEach { it.shown(true) }
        refreshChrome()
        StructuredLog.i(
            TAG,
            "Session resumed on ${width}x$height" +
                if (bounds != previous) " (re-fitted from ${previous.width}x${previous.height})" else ""
        )
        return true
    }

    /**
     * Gives the host its Surface back without ending the session: the pane displays, the apps in
     * them and the arrangement all stay, so the next [start] resumes instead of relaunching.
     * [stop] is the real teardown.
     */
    fun detach() {
        if (!running) return
        saveLayout()
        sources.values.forEach { it.shown(false) }
        mainHandler.removeCallbacks(commitPoll)
        mainHandler.removeCallbacks(dropPoll)
        mainHandler.removeCallbacks(backendPoll)
        mainHandler.removeCallbacks(lookPoll)
        mainHandler.removeCallbacks(settleCheck)
        drawnLook = null
        // Kept alive, unlike in stop(): the session is only detached and resume() carries on with it.
        onInputThread {
            inputHandler?.removeCallbacks(dragIdle)
            drag = null
            touch.cancelAll()
        }
        compositor.detachBlocking()
        StructuredLog.i(TAG, "Surface detached; ${panes.size} pane(s) kept alive")
    }

    /**
     * The panel's dpi divided by the stored content scale, which is what gives the app in a pane
     * more dp to lay itself out in without anything being scaled after the fact. Floored at 1
     * because a VirtualDisplay rejects a density of zero.
     */
    private fun storedPaneDpi(baseDpi: Int): Int =
        (baseDpi * 100 / DuoScreenStore.contentScale(context)).coerceAtLeast(1)

    private fun openPane(pane: DuoScreenPane) {
        val surface = compositor.addPaneBlocking(pane.id, pane.rect) ?: run {
            StructuredLog.e(TAG, "Pane ${pane.id} got no compositor surface")
            return
        }
        if (DuoPaneSources.isSource(pane.packageName)) {
            openSource(pane, surface)
            return
        }
        val displayId = DuoScreenDisplays.create(
            context, displayKey(pane.id), surface, pane.rect.width, pane.rect.height, paneDpi, ops
        )
        if (displayId < 0) {
            StructuredLog.e(TAG, "Pane ${pane.id} got no display")
            return
        }
        val packageName = pane.packageName ?: return
        if (!ops.isAvailable) {
            StructuredLog.w(TAG, "Pane ${pane.id}: neither Shizuku nor root is ready, $packageName not launched")
            return
        }
        val isSelf = DuoScreenSelfPane.isSelf(packageName, context.packageName)
        val component = resolveLauncherComponent(packageName, pane.id)
        val launched = ops.launchOnDisplay(displayId, packageName, component, allowSecondInstance = isSelf)
        StructuredLog.i(
            TAG,
            "Pane ${pane.id}: launch($packageName on display $displayId) = $launched" +
                " (${if (component != null) "explicit $component" else "implicit fallback"}" +
                "${if (isSelf) ", own app in its own task" else ""})"
        )
    }

    private fun openSource(pane: DuoScreenPane, surface: Surface) {
        val source = pane.packageName?.let(DuoPaneSources::create) ?: run {
            StructuredLog.w(TAG, "Pane ${pane.id}: ${pane.packageName} is not available here")
            return
        }
        sources[pane.id] = source
        source.attach(surface, pane.rect.width, pane.rect.height, paneDpi, SourceHost(pane.id, source))
        StructuredLog.i(TAG, "Pane ${pane.id}: showing ${pane.packageName}, no display or launch needed")
    }

    private inner class SourceHost(private val paneId: Int, private val source: DuoPaneSource) : DuoPaneSource.Host {
        // A late call from a source that has since been replaced must not touch the new one's pane.
        private fun ifLive(work: () -> Unit) {
            val run = { if (sources[paneId] === source) work() }
            if (Looper.myLooper() == Looper.getMainLooper()) run() else mainHandler.post(run)
        }

        override fun onContentSize(width: Int, height: Int) = ifLive {
            sourceSizes[paneId] = width to height
            compositor.setContentSize(paneId, width, height)
        }

        override fun onNotice(notice: DuoPaneSource.Notice?) = ifLive {
            if (sourceNotices[paneId] == notice) return@ifLive
            if (notice == null) sourceNotices.remove(paneId) else sourceNotices[paneId] = notice
            scheduleChromeRefresh()
        }
    }

    private fun closeSource(paneId: Int) {
        sourceNotices.remove(paneId)
        sourceSizes.remove(paneId)
        sources.remove(paneId)?.detach()
    }

    /**
     * Re-reads the phone-side settings and applies them to the running session, so choosing a
     * different app for a pane changes that pane now rather than at the next connection. Returns
     * true when a live session took the change.
     *
     * A pane whose app changed is torn down and reopened — new display, new launch — rather than
     * having the new app started over the old one, which would leave the previous app's task
     * sitting on the same display behind it. A different pane *count* is not a pane change at all
     * but a different layout, so that rebuilds the whole session on the surface we already hold.
     */
    fun applyStoredSettings(): Boolean {
        if (!running) return false
        val active = router ?: return false
        val live = active.panes.panes.sortedBy { it.id }
        val stored = DuoScreenStore.packages(context)
        if (stored.size != live.size) return restart()

        val preset = DuoScreenStore.preset(context)
        // Only when it actually moved: re-applying it would throw away an arrangement the driver
        // dragged out by hand, which the settings screen never asked to touch.
        if (preset != appliedPreset) {
            applyPreset(preset)
            appliedPreset = preset
        }

        // A changed content scale is a density change and nothing else: the panes keep their rects,
        // so there is no layout to redo — each live display is simply re-run at the new density.
        val scaled = storedPaneDpi(dpi)
        if (scaled != paneDpi) {
            paneDpi = scaled
            live.forEach { pane ->
                sources[pane.id]?.resized(pane.rect.width, pane.rect.height, paneDpi)
                val size = DuoScreenDisplays.size(displayKey(pane.id)) ?: return@forEach
                DuoScreenDisplays.resize(displayKey(pane.id), size.width, size.height, paneDpi)
            }
            StructuredLog.i(TAG, "Pane content scale applied: ${paneDpi}dpi from a ${dpi}dpi panel")
        }

        // Our own app in a pane can be either browser; moving between them is a different app too.
        val desktop = DuoScreenStore.desktopPanes(context)
        val switchedBrowser = live.filter { pane ->
            val packageName = stored.getOrNull(pane.id)
            packageName != null && DuoScreenSelfPane.isSelf(packageName, context.packageName) &&
                packageName == pane.packageName && (pane.id in desktop) != (pane.id in launchedDesktop)
        }.map { it.id }
        val changed = (active.panes.panesWithOtherPackage(stored) + switchedBrowser).distinct()
        changed.forEach { paneId ->
            active.setPackage(paneId, stored.getOrNull(paneId))
            active.panes.pane(paneId)?.let(::reopenPane)
        }
        saveLayout()
        refreshChrome()
        StructuredLog.i(
            TAG,
            "Settings applied live: ${changed.size} pane(s) swapped, preset=${preset.name}"
        )
        return true
    }

    /** Rebuilds the session from scratch on the Surface the host has already given us. */
    private fun restart(): Boolean {
        val output = hostSurface ?: return false
        val bounds = sessionBounds ?: return false
        val panelDpi = dpi
        // Checked before the teardown, not after: with no usable surface to rebuild on, tearing
        // the session down would lose the panes and put nothing in their place.
        if (!output.isValid) {
            StructuredLog.w(TAG, "The host surface is gone; the session is left for the next entry")
            return false
        }
        // This stop() is a rebuild, not an end: do NOT clear the Duo-active media gate.
        tearingDown = false
        stop()
        return start(output, bounds.width, bounds.height, panelDpi, emptyList())
    }

    /**
     * Replaces everything behind one pane: its display goes first, so the old app's windows leave
     * with it, and the compositor's texture is rebuilt before the new display renders into it.
     */
    private fun reopenPane(pane: DuoScreenPane) {
        closeSource(pane.id)
        DuoScreenDisplays.release(displayKey(pane.id))
        debouncer.cancel(pane.id)
        pendingSizes.remove(pane.id)
        openPane(pane)
    }

    /**
     * Brings back the app of every pane whose display has lost its task. That happens when the
     * driver opens the same app on the phone: Android moves the app's existing task to the phone
     * instead of starting a second one, and the pane is left black until the session is ended and
     * started again. Coming back to Duo Screen is the driver asking for the car layout, so the app
     * is launched onto its pane again, which moves it back from the phone.
     *
     * Only panes known to be empty are touched. When the system cannot say (the query is missing
     * on this Android version), a third-party pane is relaunched anyway, which only brings an app
     * already on its display to the front; our own app is not, because its pane launch always
     * makes a new instance and would stack a second browser on the first.
     */
    private fun recallVacatedPanes(): List<Int> {
        if (!ops.isAvailable) return emptyList()
        val recalled = ArrayList<Int>()
        panes.forEach { pane ->
            val packageName = pane.packageName ?: return@forEach
            val displayId = DuoScreenDisplays.displayId(displayKey(pane.id))
            if (displayId < 0) return@forEach
            val occupied = ops.hasTaskOnDisplay(displayId)
            val isSelf = DuoScreenSelfPane.isSelf(packageName, context.packageName)
            if (occupied == true || (occupied == null && isSelf)) return@forEach
            val relaunched = reload(pane.id)
            recalled += pane.id
            StructuredLog.i(TAG, "Pane ${pane.id}: $packageName ${if (occupied == false) "had left its display" else "state unknown"}; relaunched=$relaunched")
        }
        return recalled
    }

    /**
     * Panes whose app was called back from the phone when its screen went off. A launch while the
     * phone is locked can fail to start, so [settleCheck] tries these again while their display
     * is still empty, even though they drew before. Cleared when the driver unlocks the phone:
     * from then on, an empty pane is again one whose app the driver is using on the phone.
     */
    private val recalledAtScreenOff = HashSet<Int>()

    /** Which of [SETTLE_CHECK_MS] the next [settleCheck] is, and how often each pane was relaunched. */
    private var settleStep = 0
    private val settleRelaunches = HashMap<Int, Int>()

    /**
     * Starts a round of [settleCheck]s. The black car screen after switching the car off and on is
     * a pane app launched before the phone could show it — still locked, its screen off, Shizuku
     * not yet back — which the reload button fixed by hand. The check does the same on its own.
     */
    private fun scheduleSettleChecks(reason: String) {
        if (!running) return
        mainHandler.removeCallbacks(settleCheck)
        settleStep = 0
        settleRelaunches.clear()
        mainHandler.postDelayed(settleCheck, SETTLE_CHECK_MS[0])
        StructuredLog.i(TAG, "Pane check scheduled ($reason)")
    }

    /**
     * Relaunches the app of every pane that has never drawn a frame: an app launched while the
     * phone could not run it (locked, screen off, Shizuku not yet back), which leaves a black pane.
     *
     * A pane that has drawn and then lost its task is left alone. That is the driver opening the
     * pane's app on the phone - Android moves its one task there - and relaunching it onto the car
     * would pull the app out from under the driver's hands on the phone. Coming back to Duo Screen
     * ([resume], [recallVacatedPanes]) or the reload button still brings it back to the car.
     *
     * Our own app is relaunched only when its display is known to be empty, since its pane launch
     * always opens a new instance. Picture-blocking apps are left alone: their pane is meant to be
     * covered by a note.
     */
    private val settleCheck: Runnable = Runnable {
        if (!running || !ops.isAvailable || !compositor.hasContext) {
            nextSettleCheck()
            return@Runnable
        }
        var relaunched = 0
        panes.forEach { pane ->
            val packageName = pane.packageName ?: return@forEach
            if (DuoScreenProtectedApps.isProtected(packageName)) return@forEach
            val displayId = DuoScreenDisplays.displayId(displayKey(pane.id))
            if (displayId < 0) return@forEach
            val occupied = ops.hasTaskOnDisplay(displayId)
            val drawn = compositor.hasFrame(pane.id)
            val isSelf = DuoScreenSelfPane.isSelf(packageName, context.packageName)
            if (occupied == true) recalledAtScreenOff.remove(pane.id)
            // Relaunching a third-party app already on its display only brings it to the front.
            val neverShown = !drawn && (!isSelf || occupied == false)
            val recallPending = pane.id in recalledAtScreenOff && occupied == false
            if (!neverShown && !recallPending) return@forEach
            val count = settleRelaunches[pane.id] ?: 0
            if (count >= SETTLE_MAX_RELAUNCHES) return@forEach
            settleRelaunches[pane.id] = count + 1
            val ok = reload(pane.id)
            if (ok) relaunched++
            StructuredLog.i(
                TAG,
                "Pane ${pane.id}: $packageName not showing (task=$occupied frame=$drawn); relaunched=$ok"
            )
        }
        if (relaunched > 0) refreshChrome()
        nextSettleCheck()
    }

    private fun nextSettleCheck() {
        settleStep++
        if (!running || settleStep >= SETTLE_CHECK_MS.size) return
        val wait = SETTLE_CHECK_MS[settleStep] - SETTLE_CHECK_MS[settleStep - 1]
        mainHandler.postDelayed(settleCheck, wait)
    }

    /**
     * The phone's screen turning on, off, or being unlocked while a session runs.
     *
     * On or unlocked: pane apps launched while it was locked may never have started; they are
     * looked at again. Apps the driver has opened on the phone are left there: unlocking the phone
     * to use it is not the driver asking for the car layout.
     *
     * Off: the driver is done with the phone, so apps they had moved to it go back to their panes
     * on the car, and are retried while the phone stays locked (see [recalledAtScreenOff]).
     */
    private var wakeReceiver: android.content.BroadcastReceiver? = null

    private fun registerWakeReceiver() {
        if (wakeReceiver != null) return
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (!running) return
                when (intent.action) {
                    // The driver put the phone down: a pane app they had opened on it goes back
                    // to its pane on the car by itself, with no reload to press.
                    Intent.ACTION_SCREEN_OFF -> {
                        recalledAtScreenOff += recallVacatedPanes()
                        if (recalledAtScreenOff.isNotEmpty()) refreshChrome()
                    }
                    // The driver is using the phone again; stop calling apps back to the car.
                    Intent.ACTION_USER_PRESENT -> recalledAtScreenOff.clear()
                }
                scheduleSettleChecks(intent.action?.substringAfterLast('.') ?: "wake")
            }
        }
        val filter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            wakeReceiver = receiver
        }.onFailure { StructuredLog.w(TAG, "Could not listen for the phone waking: ${it.message}") }
    }

    private fun unregisterWakeReceiver() {
        val receiver = wakeReceiver ?: return
        wakeReceiver = null
        runCatching { context.unregisterReceiver(receiver) }
    }

    /**
     * A privileged backend came up after the session started — the root helper, whose `su`
     * prompt the driver may only just have answered. The panes opened without it are empty, so
     * their apps go in now.
     */
    fun onBackendReady() {
        if (!running) return
        // Displays made before the backend was there stop when the phone sleeps, and a display
        // cannot be changed into one that does not; those panes are opened again.
        if (DuoScreenOps.canCreateTrustedDisplays) {
            panes.filterNot { it.id in sources || DuoScreenDisplays.isTrusted(displayKey(it.id)) }.forEach(::reopenPane)
        }
        recallVacatedPanes()
        scheduleSettleChecks("backend ready")
        // Takes the setup card down.
        refreshChrome()
    }

    /** Re-launches a pane's app, for the "pane went black" reload action. */
    fun reload(paneId: Int): Boolean {
        val pane = router?.panes?.pane(paneId) ?: return false
        val packageName = pane.packageName ?: return false
        val displayId = DuoScreenDisplays.displayId(displayKey(paneId))
        if (displayId < 0) return false
        return ops.launchOnDisplay(
            displayId,
            packageName,
            resolveLauncherComponent(packageName, paneId),
            allowSecondInstance = DuoScreenSelfPane.isSelf(packageName, context.packageName),
        )
    }

    /**
     * Resolves [packageName]'s launcher activity to an explicit [ComponentName] with the app's own
     * package visibility (the QUERY_ALL_PACKAGES the personal/lab manifest declares, same as the
     * pane picker). Returns null when nothing resolves — then [DuoScreenPrivilegedOps.launchOnDisplay]
     * falls back to the implicit intent resolved shell-side. A null is logged, naming the package,
     * so a resulting blank pane is diagnosable rather than silent.
     */
    private fun resolveLauncherComponent(packageName: String, paneId: Int): ComponentName? {
        // Our own app resolves to MainActivity, the phone's home UI, which is the wrong screen for
        // a pane; DuoScreenSelfPane names the right one: the built-in or the desktop browser.
        val desktop = DuoScreenSelfPane.isSelf(packageName, context.packageName) &&
            paneId in DuoScreenStore.desktopPanes(context)
        if (desktop) launchedDesktop += paneId else launchedDesktop -= paneId
        DuoScreenSelfPane.activityOrNull(packageName, context.packageName, desktop)?.let { activity ->
            return ComponentName(packageName, activity)
        }
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(packageName)
        val candidates = queryLaunchableActivities(context.packageManager, intent).mapNotNull { info ->
            val activity = info.activityInfo ?: return@mapNotNull null
            DuoScreenLauncherResolver.LauncherActivity(activity.packageName, activity.name)
        }
        val activity = DuoScreenLauncherResolver.explicitActivityOrNull(packageName, candidates)
        if (activity == null) {
            StructuredLog.w(
                TAG,
                "No launcher activity resolved for $packageName" +
                    " (${candidates.size} MAIN/LAUNCHER candidate(s)); falling back to implicit launch"
            )
            return null
        }
        return ComponentName(activity.packageName, activity.activityName)
    }

    private fun queryLaunchableActivities(pm: PackageManager, intent: Intent): List<ResolveInfo> =
        if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }

    /** Reloads the selected pane, or every pane when nothing is selected. Returns how many ran. */
    fun reloadSelectedOrAll(): Int {
        val selected = selectedPaneId
        if (selected != null) return if (reload(selected)) 1 else 0
        return panes.count { reload(it.id) }
    }

    val mode: DuoScreenInputRouter.Mode
        get() = router?.mode ?: DuoScreenInputRouter.Mode.NORMAL

    fun setMode(mode: DuoScreenInputRouter.Mode) {
        if (mode == DuoScreenInputRouter.Mode.EDIT && toolbarOpen) {
            toolbarOpen = false
            mainHandler.removeCallbacks(hideToolbar)
        }
        router?.setMode(mode)
        refreshChrome()
    }

    /** Returns the mode now in effect, for a caller that drives this from one button. */
    fun toggleMode(): DuoScreenInputRouter.Mode {
        val next = if (mode == DuoScreenInputRouter.Mode.EDIT) {
            DuoScreenInputRouter.Mode.NORMAL
        } else {
            DuoScreenInputRouter.Mode.EDIT
        }
        setMode(next)
        return next
    }

    // --- host gestures, forwarded to the router which decides what they mean in the current mode ---

    fun onClick(surfaceX: Int, surfaceY: Int) {
        // The car reports taps on its surface; the layout lives in the visible area's coordinates.
        val x = surfaceX - areaLeft
        val y = surfaceY - areaTop
        val active = router
        if (active == null) {
            StructuredLog.w(TAG, "Car tap at $x,$y dropped: no live session")
            return
        }
        StructuredLog.i(TAG, "Car tap at $x,$y (${active.mode})")
        // The drawn controls sit over the panes and the gaps between them, so they are asked first.
        val shown = chrome
        val target = shown?.hit(x, y)
        if (target != null) {
            onChromeTap(target)
            return
        }
        // Likewise the open rail: a tap off it closes it and reaches nothing else.
        if (railOpen) {
            closeRail()
            return
        }
        // An open toolbar closes on a tap anywhere else, and that tap goes no further: it was
        // meant for the toolbar, not for whatever pane is under the finger.
        if (toolbarOpen) {
            closeToolbar()
            return
        }
        // The rest of the bar belongs to no pane: swallowed rather than sent to the nearest one.
        if (shown?.onBar(x, y) == true) return
        active.onClick(x, y)
        refreshChrome()
    }

    private fun onChromeTap(target: ChromeTarget) {
        StructuredLog.i(TAG, "Chrome tap: $target")
        when (target) {
            is ChromeTarget.Chip -> {
                if (applyPreset(target.preset)) appliedPreset = target.preset
            }
            is ChromeTarget.ChangeApp -> chromeListener?.onChangeAppRequested(target.paneId)
            is ChromeTarget.RailApp -> {
                closeRail()
                chromeListener?.onChangeAppRequested(target.paneId)
            }
            is ChromeTarget.Control -> when (target.kind) {
                ChromeTarget.Kind.LAYOUT -> chromeListener?.onPresetChanged(cyclePreset())
                ChromeTarget.Kind.SWAP -> swapPanes()
                ChromeTarget.Kind.RELOAD -> StructuredLog.i(TAG, "Reloaded ${reloadSelectedOrAll()} pane(s)")
                ChromeTarget.Kind.ARRANGE -> setMode(DuoScreenInputRouter.Mode.EDIT)
                ChromeTarget.Kind.DONE -> setMode(DuoScreenInputRouter.Mode.NORMAL)
                ChromeTarget.Kind.RAIL -> if (railOpen) closeRail() else openRail()
                ChromeTarget.Kind.KEYBOARD -> {
                    closeRail()
                    // The pane last tapped holds the field the driver means; else the first one.
                    val paneId = router?.lastTouchedPaneId ?: panes.minOfOrNull { it.id }
                    if (paneId != null) chromeListener?.onKeyboardRequested(paneId)
                }
                ChromeTarget.Kind.RAIL_MOVE -> {
                    val side = DuoScreenStore.railSide(context).other()
                    DuoScreenStore.setRailSide(context, side)
                    StructuredLog.i(TAG, "Quick rail moved to the ${side.name.lowercase()} edge")
                }
                ChromeTarget.Kind.GRIP ->
                    if (mode == DuoScreenInputRouter.Mode.EDIT) chrome?.barDivider?.let { router?.grabDivider(it) }
                    else if (toolbarOpen) closeToolbar() else openToolbar()
            }
        }
        // Using the toolbar keeps it up; Arrange replaces it with the arrange controls.
        if (toolbarOpen && target is ChromeTarget.Control && target.kind != ChromeTarget.Kind.GRIP) {
            if (mode == DuoScreenInputRouter.Mode.EDIT) closeToolbar() else scheduleToolbarHide()
        }
        // Using the rail keeps it up for another while.
        if (railOpen) scheduleRailHide()
        // A short pressed flash, so a tap on a drawn button is seen to have landed.
        pressedChrome = target
        refreshChrome()
        mainHandler.postDelayed({
            pressedChrome = null
            refreshChrome()
        }, PRESS_FLASH_MS)
    }

    /**
     * Opens the seam's toolbar and grabs the seam, so a drag straight after the tap on the handle
     * resizes the panes: the handle is both the way to the buttons and the seam's own grip.
     */
    private fun openToolbar() {
        toolbarOpen = true
        chrome?.barDivider?.let { router?.grabDivider(it) }
        scheduleToolbarHide()
    }

    private fun closeToolbar() {
        mainHandler.removeCallbacks(hideToolbar)
        if (!toolbarOpen) return
        toolbarOpen = false
        router?.releaseGrab()
        refreshChrome()
    }

    private fun openRail() {
        closeToolbar()
        railOpen = true
        scheduleRailHide()
    }

    private fun closeRail() {
        mainHandler.removeCallbacks(collapseRail)
        if (!railOpen) return
        railOpen = false
        refreshChrome()
    }

    private fun scheduleRailHide() {
        mainHandler.removeCallbacks(collapseRail)
        mainHandler.postDelayed(collapseRail, RAIL_HIDE_MS)
    }

    private fun scheduleToolbarHide() {
        mainHandler.removeCallbacks(hideToolbar)
        mainHandler.postDelayed(hideToolbar, TOOLBAR_HIDE_MS)
    }

    /**
     * Types [text] into the focused field of [paneId]'s app, then Enter when [submit]: what the
     * rail's keyboard sends once the driver is done typing on the car's keyboard. Text a key map
     * can spell (ASCII) is typed key by key, which every field takes; anything else (Thai) goes
     * through the clipboard and a Ctrl+V, which text fields and web pages both paste on.
     */
    fun typeText(paneId: Int, text: String, submit: Boolean = true): Boolean {
        val displayId = DuoScreenDisplays.displayId(displayKey(paneId))
        if (displayId < 0 || text.isEmpty() && !submit) return false
        val keys = if (text.isEmpty()) emptyArray()
        else runCatching { KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray()) }.getOrNull()
        if (keys == null) {
            runCatching {
                val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("AutoBridge", text))
            }.onFailure {
                StructuredLog.w(TAG, "Could not put typed text on the clipboard: $it")
                return false
            }
        }
        onInputThread {
            carInput()
            var injected = true
            if (keys != null) {
                keys.forEach { injected = ops.injectKey(it, displayId) && injected }
            } else {
                injected = pasteShortcut().all { ops.injectKey(it, displayId) }
            }
            if (submit) {
                injected = keyPress(KeyEvent.KEYCODE_ENTER).all { ops.injectKey(it, displayId) } && injected
            }
            StructuredLog.i(
                TAG,
                "Typed ${text.length} char(s) into pane $paneId (display $displayId," +
                    " ${if (keys != null) "keys" else "paste"}) injected=$injected"
            )
        }
        return true
    }

    private fun keyPress(code: Int, meta: Int = 0): List<KeyEvent> {
        val now = SystemClock.uptimeMillis()
        return listOf(
            KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta),
            KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, meta)
        )
    }

    /** Ctrl down, V with Ctrl held, Ctrl up: the paste shortcut. */
    private fun pasteShortcut(): List<KeyEvent> {
        val now = SystemClock.uptimeMillis()
        val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        return listOf(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT, 0, ctrl)) +
            keyPress(KeyEvent.KEYCODE_V, ctrl) +
            KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CTRL_LEFT, 0, 0)
    }

    /**
     * Swaps the two panes on either side of the bar — their places and sizes, each keeping its
     * app — or the first two panes when the bar has no seam (picture-in-picture: the tile and the
     * main pane trade places).
     */
    fun swapPanes(): Boolean {
        val active = router ?: return false
        val seam = chrome?.barDivider
        val ids = if (seam != null) listOf(seam.first, seam.second) else active.panes.panes.map { it.id }.sorted().take(2)
        if (ids.size < 2) return false
        val a = active.panes.pane(ids[0]) ?: return false
        val b = active.panes.pane(ids[1]) ?: return false
        active.setRect(a.id, b.rect)
        active.setRect(b.id, a.rect)
        // Whichever is now the smaller one goes on top, so a swapped picture-in-picture stays one.
        val smaller = listOf(a.id, b.id).minByOrNull { id -> active.panes.pane(id)?.rect?.let { it.width.toLong() * it.height } ?: 0L }
        smaller?.let {
            active.bringToFront(it)
            compositor.bringToFront(it)
        }
        refreshChrome()
        StructuredLog.i(TAG, "Swapped panes ${a.id} and ${b.id}")
        return true
    }

    // --- the drawn chrome ---

    private fun densityOf(panelDpi: Int): Float = (if (panelDpi > 0) panelDpi else BASELINE_DPI.toInt()) / BASELINE_DPI

    /**
     * Lays the chrome out for the panes as they are now and hands the compositor a painter for it.
     * Everything the painter reads is captured here, because it runs later on the GL thread.
     */
    /**
     * Settings > Appearance can change on the phone while the panes are up. :duoscreen cannot
     * watch the app's store, so the controller reads the car look ([CarLook.current], a few field
     * reads) once a second and redraws the chrome when it moved; the chrome otherwise only
     * repaints on its own events.
     */
    private var drawnLook: CarLook? = null
    private val lookPoll = object : Runnable {
        override fun run() {
            if (!running) return
            if (CarLook.current() != drawnLook) refreshChrome()
            mainHandler.postDelayed(this, LOOK_POLL_MS)
        }
    }

    private fun refreshChrome() {
        if (!running) return
        if (drawnLook == null) mainHandler.postDelayed(lookPoll, LOOK_POLL_MS)
        drawnLook = CarLook.current()
        val active = router ?: return
        val bounds = sessionBounds ?: return
        val labels = ChromeLabels(
            swap = context.getString(R.string.duo_swap),
            done = context.getString(R.string.duo_done),
            changeApp = context.getString(R.string.duo_change_app),
            chips = mapOf(
                DuoScreenPreset.EVEN_COLUMNS to context.getString(R.string.duo_chip_side_by_side),
                DuoScreenPreset.STACKED_60_40 to context.getString(R.string.duo_chip_stacked),
                DuoScreenPreset.PICTURE_IN_PICTURE to context.getString(R.string.duo_chip_pip)
            )
        )
        val panes = active.panes.panes
        val editing = active.mode == DuoScreenInputRouter.Mode.EDIT
        val laidOut = DuoScreenChrome.compute(
            panes, bounds, density, editing, labels, chromeRenderer::measure,
            toolbarOpen = toolbarOpen && !editing,
            // On the phone its tab would lie on a map that must stay uncovered; the seam's toolbar and
            // Arrange reach everything it offers.
            railSide = DuoScreenStore.railSide(context).takeIf { place == Place.CAR },
            railOpen = railOpen && !editing
        )
        chrome = laidOut
        val apps = if (editing || (railOpen && laidOut.rail?.panel != null)) {
            panes.associate { it.id to appFor(it.packageName, it.id in DuoScreenStore.desktopPanes(context)) }
        } else emptyMap()
        val titles = if (editing) panes.associate { pane ->
            pane.id to context.getString(R.string.duo_card_title, pane.id + 1, apps[pane.id]?.label.orEmpty())
        } else emptyMap()
        // With one card chosen, the others say what a tap on them does instead of their share.
        val chosen = active.selectedPaneId
        val shares = if (editing) laidOut.cards.associate { card ->
            if (chosen != null && card.paneId != chosen) return@associate card.paneId to context.getString(R.string.duo_tap_to_swap)
            card.paneId to context.getString(
                when (card.shareAxis) {
                    DuoScreenChrome.ShareAxis.HEIGHT -> R.string.duo_share_height
                    DuoScreenChrome.ShareAxis.WIDTH -> R.string.duo_share_width
                    DuoScreenChrome.ShareAxis.AREA -> R.string.duo_share_area
                },
                card.sharePercent
            )
        } else emptyMap()
        val frame = ChromeFrame(
            chrome = laidOut,
            density = density,
            focusedPaneId = active.lastTouchedPaneId,
            selectedPaneId = active.selectedPaneId,
            swapTargetId = active.swapTargetId,
            gripGrabbed = active.divider != null,
            pressed = pressedChrome,
            currentPreset = DuoScreenStore.preset(context),
            paneCount = DuoScreenStore.paneCount(context),
            titles = titles,
            shares = shares,
            apps = apps,
            labels = labels,
            setup = setupNotice(panes).takeIf { sources.isEmpty() },
            blockedPanes = blockedPanes(panes)
        )
        val renderer = chromeRenderer
        compositor.setOverlay { canvas: Canvas -> renderer.draw(canvas, frame) }
    }

    /**
     * The card over the panes while neither Shizuku nor root is ready, or null. While it shows,
     * [backendPoll] keeps looking, so granting access on the phone fills the panes without the
     * driver having to leave Duo Screen and come back.
     */
    private fun setupNotice(panes: List<DuoScreenPane>): SetupNotice? {
        mainHandler.removeCallbacks(backendPoll)
        if (ops.isAvailable) return null
        mainHandler.postDelayed(backendPoll, BACKEND_POLL_MS)
        // Said as the one step that is missing, so "Shizuku stopped after a reboot" does not read
        // like "Shizuku was never set up".
        val step = DuoScreenOps.setupStep(context)
        shownSetupStep = step
        val (title, body) = when (step) {
            DuoScreenOps.SetupStep.INSTALL_SHIZUKU ->
                R.string.duo_screen_card_install_title to R.string.duo_screen_card_install_text
            DuoScreenOps.SetupStep.START_SHIZUKU ->
                R.string.duo_screen_card_start_title to R.string.duo_screen_card_start_text
            DuoScreenOps.SetupStep.ALLOW_SHIZUKU ->
                R.string.duo_screen_card_allow_title to R.string.duo_screen_card_allow_text
            DuoScreenOps.SetupStep.ALLOW_ROOT ->
                R.string.duo_screen_card_root_title to R.string.duo_screen_card_root_text
            DuoScreenOps.SetupStep.CONNECT_ADB ->
                R.string.duo_screen_card_adb_title to R.string.duo_screen_card_adb_text
            null -> R.string.duo_screen_banner_title to R.string.duo_screen_banner_text
        }
        return SetupNotice(
            title = context.getString(title),
            body = context.getString(body),
            apps = panes.mapNotNull { it.packageName }.distinct().map(::appFor)
        )
    }

    /** The step the setup card says now, so the poll redraws it only when that changes. */
    private var shownSetupStep: DuoScreenOps.SetupStep? = null

    /**
     * Re-posts itself while nothing is ready. The card is redrawn only when the missing step
     * changes (Shizuku started, say, but AutoBridge not yet allowed), not on every check.
     */
    private val backendPoll: Runnable = object : Runnable {
        override fun run() {
            if (!running) return
            when {
                ops.isAvailable -> onBackendReady()
                DuoScreenOps.setupStep(context) != shownSetupStep -> refreshChrome()
                else -> mainHandler.postDelayed(this, BACKEND_POLL_MS)
            }
        }
    }

    /** The note each pane holding a picture-blocking app gets instead of a black square. */
    private fun blockedPanes(panes: List<DuoScreenPane>): Map<Int, BlockedPaneNotice> =
        protectedPanes(panes) + sourcePanes(panes)

    /**
     * What a session with a source in it says per pane: the source's own note, and the missing
     * Shizuku step on app panes only. The setup card would lie over a source that needs none of it.
     */
    private fun sourcePanes(panes: List<DuoScreenPane>): Map<Int, BlockedPaneNotice> {
        if (sources.isEmpty()) return emptyMap()
        val setup = setupNotice(panes)
        return panes.mapNotNull { pane ->
            val app = appFor(pane.packageName)
            val source = sourceNotices[pane.id]
            when {
                source != null -> pane.id to BlockedPaneNotice(source.title, source.body, app)
                setup != null && pane.packageName != null && pane.id !in sources ->
                    pane.id to BlockedPaneNotice(setup.title, setup.body, app)
                else -> null
            }
        }.toMap()
    }

    private fun protectedPanes(panes: List<DuoScreenPane>): Map<Int, BlockedPaneNotice> =
        panes.filter { DuoScreenProtectedApps.isProtected(it.packageName) }.associate { pane ->
            val app = appFor(pane.packageName, pane.id in DuoScreenStore.desktopPanes(context))
            pane.id to BlockedPaneNotice(
                title = context.getString(R.string.duo_protected_pane_title, app.label),
                body = context.getString(R.string.duo_protected_pane_text),
                app = app
            )
        }

    /** A pane app's name and icon for its Arrange card, loaded once per package. */
    private fun appFor(packageName: String?, desktop: Boolean = false): PaneApp {
        if (packageName == null) return PaneApp(context.getString(R.string.duo_screen_pane_empty), null)
        val self = DuoScreenSelfPane.isSelf(packageName, context.packageName)
        val key = if (self && desktop) "$packageName#desktop" else packageName
        appInfo[key]?.let { return it }
        val pm = context.packageManager
        val loaded = if (DuoPaneSources.isSource(packageName)) {
            val source = panes.firstOrNull { it.packageName == packageName }?.let { sources[it.id] }
                ?: return PaneApp(context.getString(R.string.duo_screen_pane_empty), null)
            PaneApp(source.label, source.icon?.let { icon -> iconBitmap { icon } })
        } else if (self) {
            val label = context.getString(if (desktop) R.string.duo_screen_desktop_pane else R.string.duo_screen_self_pane)
            PaneApp(label, iconBitmap { pm.getApplicationIcon(packageName) })
        } else {
            val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString() }
                .getOrDefault(packageName)
            PaneApp(label, iconBitmap { pm.getApplicationIcon(packageName) })
        }
        appInfo[key] = loaded
        return loaded
    }

    private fun iconBitmap(load: () -> android.graphics.drawable.Drawable): Bitmap? = runCatching {
        val drawable = load()
        Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888).also { bitmap ->
            drawable.setBounds(0, 0, ICON_PX, ICON_PX)
            drawable.draw(Canvas(bitmap))
        }
    }.getOrNull()

    fun onScroll(dx: Int, dy: Int) {
        logGesture("scroll", "$dx,$dy")
        router?.onScroll(dx, dy)
    }

    fun onFling(velocityX: Int, velocityY: Int) {
        logGesture("fling", "$velocityX,$velocityY")
        router?.onFling(velocityX, velocityY)
    }

    fun onScale(focusX: Int, focusY: Int, scaleFactor: Float) {
        logGesture("scale", "focus $focusX,$focusY x$scaleFactor")
        router?.onScale(focusX - areaLeft, focusY - areaTop, scaleFactor)
    }

    private var lastGestureLogMs = 0L

    /**
     * Writes the first drag, fling or pinch the car host sends in each second. A head unit that
     * never delivers one of them is the difference between a layout that can be dragged on the
     * desktop head unit and one that cannot in the car, and without this line the log could not
     * say which it is. Throttled because a drag is dozens of events.
     */
    private fun logGesture(kind: String, detail: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastGestureLogMs < GESTURE_LOG_INTERVAL_MS) return
        lastGestureLogMs = now
        StructuredLog.i(TAG, "Car $kind $detail (${mode})")
    }

    /**
     * Ends the whole session, including every pane's VirtualDisplay, and so relaunches every pane
     * app next time. A host Surface coming and going is **not** this: that is [detach] and
     * [resume], which keep the context, the displays and the running apps.
     *
     * This used to be what onSurfaceDestroyed did, on the reasoning that a display renders into a
     * SurfaceTexture owned by the compositor's EGL context and that context dies with the host
     * Surface. Only the EGLSurface has to die with it — the context, and everything it owns,
     * outlives the window it was drawn into (see [DuoScreenCompositor.attachBlocking]).
     */
    fun stop() {
        if (!running) return
        saveLayout()
        running = false
        selectedPaneId = null
        toolbarOpen = false
        mainHandler.removeCallbacksAndMessages(null)
        drawnLook = null
        chromeRefreshPosted = false
        loggedSeam = null
        debouncer.cancelAll()
        pendingSizes.clear()
        releaseInputThread()
        unregisterWakeReceiver()
        recalledAtScreenOff.clear()
        router?.panes?.panes?.forEach { pane ->
            closeSource(pane.id)
            compositor.removePane(pane.id)
            DuoScreenDisplays.release(displayKey(pane.id))
        }
        router = null
        sessionBounds = null
        compositor.stopBlocking()
        if (place == Place.CAR) CarScreenPower.sessionEnded()
        // Clear the Duo-active media gate ONLY on real teardown, never on restart()'s internal
        // stop(): restart() leaves tearingDown false so the flag stays true across a live rebuild;
        // a true teardown (release()/harness) sets it true so the flag drops exactly once.
        if (tearingDown && place == Place.CAR) DuoSessionState.sessionEnded()
        StructuredLog.i(TAG, "Session stopped")
    }

    private fun saveLayout() {
        val bounds = sessionBounds ?: return
        val current = router?.panes?.panes ?: return
        if (current.isEmpty()) return
        // Saved by pane id, not z-order, so a restored session keeps pane 0 as pane 0.
        DuoScreenStore.save(context, bounds, current.sortedBy { it.id })
    }

    /** Runs [work] on [inputThread], starting it if this is the first event of a session. */
    private fun onInputThread(work: () -> Unit) {
        val live = inputHandler?.takeIf { inputThread?.isAlive == true }
        val handler = live ?: run {
            val thread = HandlerThread(INPUT_THREAD_NAME).also { it.start() }
            inputThread = thread
            Handler(thread.looper).also { inputHandler = it }
        }
        handler.post { work() }
    }

    /**
     * Ends the input thread, letting what is already queued run first — the last thing queued is
     * the pointer-release, and dropping it would leave a pane's app believing a finger is still
     * down on it.
     */
    private fun releaseInputThread() {
        val handler = inputHandler
        if (handler == null) {
            touch.cancelAll()
        } else {
            handler.removeCallbacks(dragIdle)
            handler.post {
                drag = null
                touch.cancelAll()
            }
            inputThread?.quitSafely()
        }
        inputHandler = null
        inputThread = null
    }

    // --- DuoScreenInputPort ---

    override fun forwardTap(paneId: Int, localX: Int, localY: Int) {
        carInput()
        sources[paneId]?.let { source ->
            val rect = router?.panes?.pane(paneId)?.rect ?: return
            val (width, height) = sourceSizes[paneId] ?: (rect.width to rect.height)
            DuoScreenLayout.toContent(localX, localY, rect, width, height)?.let { (x, y) -> source.tap(x, y) }
            return
        }
        val displayId = DuoScreenDisplays.displayId(displayKey(paneId))
        if (displayId < 0) {
            StructuredLog.w(TAG, "Tap on pane $paneId dropped: it has no display")
            return
        }
        val pane = router?.panes?.pane(paneId) ?: return
        val size = DuoScreenDisplays.size(displayKey(paneId)) ?: return
        // The router hands over pane-local surface pixels; the display may be running at another
        // size, in which case the image is stretched and the touch has to be stretched with it.
        val (x, y) = DuoScreenLayout.scaleToDisplay(localX, localY, pane.rect, size.width, size.height)
        // Geometry is read here, on the caller's thread, where the pane set and the displays are
        // written; only the injection itself goes to the input thread.
        onInputThread {
            finishDrag()
            // A tap on a pane whose app was taken to the phone has nothing to land on: bring the
            // app back to the pane instead, which is what the driver tapping a black pane wants.
            if (pane.packageName != null && ops.hasTaskOnDisplay(displayId) == false) {
                val relaunched = reload(paneId)
                StructuredLog.i(TAG, "Tap on empty pane $paneId (${pane.packageName}); relaunched=$relaunched")
                return@onInputThread
            }
            val injected = touch.tap(displayId, x, y)
            // A refused injection is silent otherwise: it is what an unavailable Shizuku looks
            // like from the car, a screen that simply does not react.
            StructuredLog.i(
                TAG,
                "Tap on pane $paneId -> display $displayId at $x,$y injected=$injected" +
                    " (privileged=${ops.isAvailable})"
            )
        }
    }

    /**
     * The host reports a scroll as a distance, with no position (see [DuoScreenInputRouter]), so it
     * is replayed as a drag starting at the pane's centre — the only point guaranteed to be inside
     * the pane — moving by the opposite of the scrolled distance, the direction content travels.
     */
    /**
     * One finger held down across a whole swipe. The host reports a swipe as a run of scroll
     * distances with no position; each used to be replayed as a drag of its own from the pane's
     * centre (down, a few moves, up). A map then saw dozens of tiny separate drags: the short ones
     * fell inside its touch slop and were dropped, and each lift could start a small fling, so the
     * map lagged behind the finger and then overshot. Now the first scroll puts a finger down,
     * every later one moves it, and it is lifted once the scrolls stop ([DRAG_IDLE_MS]) or the
     * host reports the fling that ends the swipe. Only ever touched on the input thread.
     */
    private class Drag(val paneId: Int, val displayId: Int, var x: Int, var y: Int)

    private var drag: Drag? = null
    private val dragIdle = Runnable { finishDrag() }

    /** Lifts the finger of the drag in progress, if any. Input thread only. */
    private fun finishDrag() {
        inputHandler?.removeCallbacks(dragIdle)
        val active = drag ?: return
        drag = null
        touch.touchUp(active.displayId, DuoScreenTouchController.POINTER_ID, active.x, active.y)
    }

    override fun forwardScroll(paneId: Int, dx: Int, dy: Int) {
        carInput()
        sources[paneId]?.let { source ->
            val rect = router?.panes?.pane(paneId)?.rect ?: return
            val (width, height) = sourceSizes[paneId] ?: (rect.width to rect.height)
            val shown = DuoScreenLayout.aspectFit(rect, width, height)
            source.scroll(dx * width / shown.width.coerceAtLeast(1), dy * height / shown.height.coerceAtLeast(1))
            return
        }
        val displayId = DuoScreenDisplays.displayId(displayKey(paneId))
        val pane = router?.panes?.pane(paneId) ?: return
        if (displayId < 0) return
        // Centre and distance both belong to the display's coordinate space, not the pane rect's;
        // see DuoScreenLayout.scaleToDisplay.
        val size = DuoScreenDisplays.size(displayKey(paneId)) ?: return
        val centreX = size.width / 2
        val centreY = size.height / 2
        val (scrollX, scrollY) =
            DuoScreenLayout.scaleDeltaToDisplay(dx, dy, pane.rect, size.width, size.height)
        onInputThread {
            var active = drag
            // A swipe that moved to the other pane ends the one before it.
            if (active != null && (active.paneId != paneId || active.displayId != displayId)) {
                finishDrag()
                active = null
            }
            if (active == null) {
                if (!touch.touchDown(displayId, DuoScreenTouchController.POINTER_ID, centreX, centreY)) {
                    return@onInputThread
                }
                active = Drag(paneId, displayId, centreX, centreY).also { drag = it }
            }
            var x = active.x - scrollX
            var y = active.y - scrollY
            // Run out of display: lift where the finger is and put it down again at the centre,
            // the way a person re-grips a long scroll, instead of clamping and losing distance.
            val margin = DRAG_EDGE_MARGIN
            if (x !in margin..size.width - margin || y !in margin..size.height - margin) {
                finishDrag()
                if (!touch.touchDown(displayId, DuoScreenTouchController.POINTER_ID, centreX, centreY)) {
                    return@onInputThread
                }
                active = Drag(paneId, displayId, centreX, centreY).also { drag = it }
                x = (centreX - scrollX).coerceIn(margin, size.width - margin)
                y = (centreY - scrollY).coerceIn(margin, size.height - margin)
            }
            if (touch.touchMove(displayId, intArrayOf(DuoScreenTouchController.POINTER_ID), intArrayOf(x), intArrayOf(y))) {
                active.x = x
                active.y = y
            }
            inputHandler?.let { handler ->
                handler.removeCallbacks(dragIdle)
                handler.postDelayed(dragIdle, DRAG_IDLE_MS)
            }
        }
    }

    /**
     * The end of a swipe. With a drag in progress the finger is simply lifted now, so the app
     * measures the speed from the real moves just sent and flings as far as the driver meant.
     * Without one (a fling the host reported on its own) it falls back to the damped scroll.
     */
    override fun forwardFling(paneId: Int, velocityX: Int, velocityY: Int) {
        carInput()
        sources[paneId]?.let { it.fling(velocityX, velocityY); return }
        onInputThread {
            if (drag?.paneId == paneId) finishDrag()
            else mainHandler.post { forwardScroll(paneId, velocityX / 8, velocityY / 8) }
        }
    }

    override fun onDividerGrabbed(divider: DuoScreenLayout.Divider?) {
        // The overlay draws the grabbed grip; the old filled band over the seam is not needed.
        scheduleChromeRefresh()
        // This is called again on every step of a seam drag, to move the grip with it. Only a grab
        // or a release is worth a line: the log is mirrored to a file, and a write per drag event
        // was part of what made the seam lag behind the finger.
        val seam = divider?.let { Triple(it.first, it.second, it.axis) }
        if (seam == loggedSeam) return
        loggedSeam = seam
        StructuredLog.i(
            TAG,
            divider?.let { "Grabbed the ${it.axis} seam between panes ${it.first} and ${it.second}" }
                ?: "Released the seam"
        )
    }

    override fun onSelectionChanged(paneId: Int?) {
        selectedPaneId = paneId
        // The selection outline is drawn by the overlay, above its dimmed card.
        refreshChrome()
        // Keep the compositor's draw order in step with the pane set's: the router has already
        // moved the selected pane to the front of its own z-order.
        paneId?.let(compositor::bringToFront)
        StructuredLog.i(TAG, "Selected pane: ${paneId ?: "none"}")
    }

    /**
     * The quad moves now so the image follows the finger; the VirtualDisplay behind it is only
     * resized once [DuoScreenResizeDebouncer] reports the gesture has been quiet, because that is
     * the expensive half and the hosted app relayouts for every size it is given.
     */
    override fun onPaneRectChanged(paneId: Int, rect: Rect) {
        compositor.setRect(paneId, rect)
        // Dragging the seam from the toolbar's handle is using it: keep it up until the drag ends.
        if (toolbarOpen) scheduleToolbarHide()
        scheduleChromeRefresh()
        pendingSizes[paneId] = rect
        // A pane being dragged is let go once the drag rests, the only "finger up" the host gives;
        // the longer seam wait, so a pause mid-drag does not drop the pane on whatever is under it.
        if (router?.isDraggingPane == true) {
            mainHandler.removeCallbacks(dropPoll)
            mainHandler.postDelayed(dropPoll, DIVIDER_QUIET_PERIOD_MS)
        }
        val quiet = if (router?.divider != null) DIVIDER_QUIET_PERIOD_MS else QUIET_PERIOD_MS
        debouncer.onResizeActivity(paneId, SystemClock.uptimeMillis(), quiet)
        mainHandler.removeCallbacks(commitPoll)
        mainHandler.postDelayed(commitPoll, quiet)
    }

    /** Lets go of a dragged pane: over another pane the two swap, as the Swap button would. */
    private val dropPoll = Runnable {
        val active = router ?: return@Runnable
        val swapped = active.endDrag() ?: return@Runnable
        // The dragged pane was brought to front on selection; keep the compositor's order in step.
        compositor.bringToFront(swapped.first)
        refreshChrome()
        StructuredLog.i(TAG, "Dragged pane ${swapped.first} onto pane ${swapped.second}: swapped")
    }

    override fun onSwapTargetChanged(paneId: Int?) = scheduleChromeRefresh()

    override fun onPanesSwapped(first: Int, second: Int) {
        val active = router ?: return
        // Whichever is now the smaller one goes on top, so a swapped picture-in-picture stays one.
        listOf(first, second).minByOrNull { id -> active.panes.pane(id)?.rect?.let { it.width.toLong() * it.height } ?: 0L }
            ?.let { active.bringToFront(it); compositor.bringToFront(it) }
        refreshChrome()
        StructuredLog.i(TAG, "Swapped panes $first and $second (tap)")
    }

    private var loggedSeam: Triple<Int, Int, DuoScreenLayout.Axis>? = null
    private var chromeRefreshPosted = false
    private val chromeRefresh = Runnable {
        chromeRefreshPosted = false
        refreshChrome()
    }

    /**
     * One seam step reports both panes' new rects and the moved grip - three calls that each
     * used to lay the chrome out and repaint the whole overlay. They now ask for one refresh,
     * run once the step is done.
     */
    private fun scheduleChromeRefresh() {
        if (chromeRefreshPosted) return
        chromeRefreshPosted = true
        mainHandler.post(chromeRefresh)
    }

    // Explicit type: the lambda reschedules itself, which inference cannot resolve on its own.
    private val commitPoll: Runnable = Runnable {
        debouncer.pollReadyToCommit(SystemClock.uptimeMillis()).forEach { paneId ->
            val rect = pendingSizes.remove(paneId) ?: return@forEach
            sources[paneId]?.let { source ->
                compositor.commitSize(paneId, rect.width, rect.height)
                source.resized(rect.width, rect.height, paneDpi)
                return@forEach
            }
            // A pane that was dragged but not resized has nothing to commit, and committing it
            // anyway is a configuration change the hosted app answers with a blank relayout —
            // the blink after every move. Only a real size change goes through.
            if (!DuoScreenDisplays.needsResize(displayKey(paneId), rect.width, rect.height, paneDpi)) return@forEach
            compositor.commitSize(paneId, rect.width, rect.height)
            DuoScreenDisplays.resize(displayKey(paneId), rect.width, rect.height, paneDpi)
            StructuredLog.i(TAG, "Pane $paneId committed ${rect.width}x${rect.height}")
        }
        saveLayout()
        if (pendingSizes.isNotEmpty()) {
            mainHandler.postDelayed(commitPoll, if (router?.divider != null) DIVIDER_QUIET_PERIOD_MS else QUIET_PERIOD_MS)
        }
    }
}
