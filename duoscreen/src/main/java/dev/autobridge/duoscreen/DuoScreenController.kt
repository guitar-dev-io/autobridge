package dev.autobridge.duoscreen

import android.animation.ValueAnimator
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
import android.view.MotionEvent
import android.view.Surface
import dev.autobridge.car.DuoSessionState
import dev.autobridge.design.CarLook
import dev.autobridge.logging.StructuredLog
import dev.autobridge.power.CarScreenPower
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Picture
import dev.autobridge.duoscreen.chrome.ChromeFrame
import dev.autobridge.duoscreen.chrome.ChromeLabels
import dev.autobridge.duoscreen.chrome.ChromeTarget
import dev.autobridge.duoscreen.chrome.DuoScreenChrome
import dev.autobridge.duoscreen.chrome.DuoScreenChromeRenderer
import dev.autobridge.duoscreen.chrome.FocusFade
import dev.autobridge.duoscreen.chrome.PaneApp
import dev.autobridge.duoscreen.chrome.SetupNotice
import dev.autobridge.duoscreen.chrome.BlockedPaneNotice
import dev.autobridge.duoscreen.input.DuoScreenInputPort
import dev.autobridge.duoscreen.input.DuoScreenInputRouter
import dev.autobridge.duoscreen.input.DuoScreenTouchController
import dev.autobridge.duoscreen.input.PaneTouchStream
import dev.autobridge.duoscreen.input.PinchFingers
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
import dev.autobridge.duoscreen.source.DuoPaneHost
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
    private val ops: DuoScreenPrivilegedOps = DuoScreenOps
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

        const val SECOND_POINTER_ID = 1
        const val PINCH_MOVES = 3
        val PINCH_IDS = intArrayOf(DuoScreenTouchController.POINTER_ID, SECOND_POINTER_ID)

        const val INPUT_THREAD_NAME = "AutoBridgeDuoInput"

        const val GESTURE_LOG_INTERVAL_MS = 1_000L

        /** How long a tapped bar control shows as pressed. */
        const val PRESS_FLASH_MS = 150L

        /** One frame of the active mark moving between panes. */
        const val FOCUS_FRAME_MS = 16L

        /** How long after its last step a pinch still holds its pane. */
        const val PINCH_HOLD_MS = 300L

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

    /** What the car screen has to do for the drawn controls that it alone can: toasts and screens. */
    interface ChromeListener {
        fun onPresetChanged(preset: DuoScreenPreset) {}
        fun onChangeAppRequested(paneId: Int) {}

        /** The rail's keyboard: the car screen opens a keyboard and hands the text to [typeText]. */
        fun onKeyboardRequested(paneId: Int) {}

        /** A pane source has a word for the driver; see [DuoPaneSource]. */
        fun onMessage(text: String) {}
    }

    var chromeListener: ChromeListener? = null

    private val chromeRenderer = DuoScreenChromeRenderer()

    /** The navigation widget beside the panes, when the user placed one there. */
    private val navPanel = DuoScreenNavPanel(context)
    private var navRect: dev.autobridge.navigation.NavRect? = null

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

    /** The panes showing a [DuoPaneSource] instead of an app, by pane id. */
    private val sources = HashMap<Int, DuoPaneSource.Session>()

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
    private var stableArea: android.graphics.Rect? = null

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
            CarScreenPower.sessionStarted(context)
            DuoSessionState.sessionStarted()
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
        watchNavigation()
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
        CarScreenPower.sessionStarted(context)
        DuoSessionState.sessionStarted()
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
    fun applyPreset(preset: DuoScreenPreset): Boolean {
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

    /** Lays the panes back out on the stored preset, discarding a hand-made arrangement. */
    fun reapplyPreset(): Boolean {
        val preset = DuoScreenStore.preset(context)
        if (!applyPreset(preset)) return false
        appliedPreset = preset
        return true
    }

    /** Steps to the next preset and returns it, for a caller driving this from one button. */
    fun cyclePreset(): DuoScreenPreset {
        val next = DuoScreenStore.preset(context).next()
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
        refit("Visible area")
    }

    /**
     * The part of the surface the car keeps clear whatever it shows. The visible area grows when the
     * host hides its button after a few seconds and shrinks at the next touch; following it resized
     * both pane displays each time, so the picture jumped and the buttons moved under the finger.
     */
    fun setStableArea(rect: android.graphics.Rect) {
        if (rect.width() < MIN_AREA_PX || rect.height() < MIN_AREA_PX) return
        if (rect == stableArea) return
        stableArea = android.graphics.Rect(rect)
        refit("Stable area")
    }

    /** Re-lays a live session out in whatever area is left for the panes now. */
    private fun refit(why: String) {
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
        StructuredLog.i(TAG, "$why ${area.toShortString()}: re-fitted from ${previous.width}x${previous.height}")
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

    /** Where the panes go: [hostArea] less the navigation panel. */
    private fun contentArea(): android.graphics.Rect {
        val (rest, panel) = navPanel.split(hostArea())
        navRect = panel
        return rest
    }

    private fun watchNavigation() = navPanel.start(onLayout = {
        refit("Navigation panel")
        // A change that leaves the pane bounds as they were (left to right) still moves them.
        if (running) applyArea(contentArea())
        refreshChrome()
    }, onContent = ::paintNavigation)

    private fun paintNavigation() {
        if (!running) return
        val panel = navRect
        if (panel == null) compositor.setSidePanel(0, 0, 0, 0, null)
        else compositor.setSidePanel(panel.left, panel.top, panel.width, panel.height, navPanel.painter(panel, density))
    }

    /** The stable area, else the visible one, clipped to the surface; all of it when neither fits. */
    private fun hostArea(): android.graphics.Rect {
        val whole = android.graphics.Rect(0, 0, surfaceWidth, surfaceHeight)
        return listOfNotNull(stableArea, visibleArea).firstNotNullOfOrNull { reported ->
            android.graphics.Rect(reported).takeIf { it.intersect(whole) && it.width() >= MIN_AREA_PX && it.height() >= MIN_AREA_PX }
        } ?: whole
    }

    private fun applyArea(area: android.graphics.Rect) {
        areaLeft = area.left
        areaTop = area.top
        compositor.setContentArea(area.left, area.top, area.width(), area.height())
        paintNavigation()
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
        watchNavigation()
        val bounds = DuoScreenChrome.boundsFor(area.width(), area.height(), density)
        sessionBounds = bounds
        active.bounds = bounds
        if (bounds != previous) fitPanes(active, previous, bounds)
        sources.values.forEach { it.setVisible(true) }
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
        mainHandler.removeCallbacks(commitPoll)
        mainHandler.removeCallbacks(dropPoll)
        mainHandler.removeCallbacks(backendPoll)
        mainHandler.removeCallbacks(lookPoll)
        mainHandler.removeCallbacks(settleCheck)
        drawnLook = null
        navPanel.stop()
        forgetFingers()
        mainHandler.removeCallbacks(endPinch)
        // Kept alive, unlike in stop(): the session is only detached and resume() carries on with it.
        onInputThread {
            inputHandler?.removeCallbacks(dragIdle)
            inputHandler?.removeCallbacks(pinchIdle)
            drag = null
            pinch = null
            touch.cancelAll()
        }
        sources.values.forEach { it.setVisible(false) }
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
            context, pane.id, surface, pane.rect.width, pane.rect.height, paneDpi, ops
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
        val source = DuoPaneSources.find(pane.packageName)
        if (source == null) {
            StructuredLog.i(TAG, "Pane ${pane.id}: ${pane.packageName} is switched off; left empty")
            return
        }
        val paneDensity = dpi
        val session = source.open(object : DuoPaneHost {
            override val compositor = this@DuoScreenController.compositor
            override val paneId = pane.id
            override val surface = surface
            override val rect = pane.rect
            override val dpi = paneDensity
            override fun redraw() = scheduleChromeRefresh()
            override fun message(text: String) {
                chromeListener?.onMessage(text)
            }
        }) ?: return
        sources[pane.id] = session
        StructuredLog.i(TAG, "Pane ${pane.id}: showing ${source.id}")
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
                val size = DuoScreenDisplays.size(pane.id) ?: return@forEach
                DuoScreenDisplays.resize(pane.id, size.width, size.height, paneDpi)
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
        sources.remove(pane.id)?.close()
        DuoScreenDisplays.release(pane.id)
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
            val displayId = DuoScreenDisplays.displayId(pane.id)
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
            val displayId = DuoScreenDisplays.displayId(pane.id)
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
            panes.filterNot { DuoScreenDisplays.isTrusted(it.id) || it.id in sources }.forEach(::reopenPane)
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
        val displayId = DuoScreenDisplays.displayId(paneId)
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
        // The navigation panel is for reading only: a tap on it must not reach a pane or a seam.
        if (onNavPanel(surfaceX, surfaceY)) return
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

    /** The fingers held on pane apps, from a host that hands over real touches. Main thread only. */
    private val fingers = PaneTouchStream()

    /**
     * A touch exactly as the window got it, for a host that is a window of ours rather than the car
     * library's surface: the pane under the first finger becomes the active one as it goes down, and
     * its app gets that very finger, not a replay worked out once the gesture has a name.
     *
     * True while pane apps have the gesture. False for one that began on the drawn controls, off the
     * panes, on a pane AutoBridge draws itself or while arranging: those are for [onClick],
     * [onScroll] and the rest, for the whole gesture. Decided at the first finger.
     */
    fun onTouch(event: MotionEvent): Boolean {
        val index = event.actionIndex
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelFingers()
                val x = event.x.toInt() - areaLeft
                val y = event.y.toInt() - areaTop
                val active = router ?: return false
                if (!reachesPanes(x, y)) return false
                val pane = active.press(x, y) ?: return false
                logGesture("touch", "pane ${pane.id}")
                return pressFinger(event.getPointerId(index), x, y, pane)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (fingers.isEmpty) return false
                val x = event.getX(index).toInt() - areaLeft
                val y = event.getY(index).toInt() - areaTop
                // It does not move the active mark: that stays with the finger the gesture began with.
                if (reachesPanes(x, y)) router?.paneFor(x, y)?.let { pressFinger(event.getPointerId(index), x, y, it) }
            }
            MotionEvent.ACTION_MOVE -> {
                if (fingers.isEmpty) return false
                CarScreenPower.carInput()
                (0 until event.pointerCount)
                    .mapNotNull { fingers.move(event.getPointerId(it), event.getX(it).toInt() - areaLeft, event.getY(it).toInt() - areaTop) }
                    .groupBy { it.paneId }
                    .forEach { (paneId, points) -> moveFingers(paneId, points) }
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                if (fingers.isEmpty) return false
                fingers.up(event.getPointerId(index), event.getX(index).toInt() - areaLeft, event.getY(index).toInt() - areaTop)
                    ?.let(::liftFinger)
            }
            MotionEvent.ACTION_CANCEL -> cancelFingers()
        }
        return true
    }

    /** Whether a touch here gets as far as the panes: nothing AutoBridge draws is open or in the way. */
    private fun reachesPanes(x: Int, y: Int): Boolean {
        if (mode != DuoScreenInputRouter.Mode.NORMAL || toolbarOpen || railOpen) return false
        if (onNavPanel(x + areaLeft, y + areaTop)) return false
        val shown = chrome ?: return true
        return shown.hit(x, y) == null && !shown.onBar(x, y)
    }

    private fun onNavPanel(surfaceX: Int, surfaceY: Int): Boolean = navRect?.let {
        surfaceX >= it.left && surfaceX < it.right && surfaceY >= it.top && surfaceY < it.bottom
    } == true

    /** A pane's display and its size, read on the main thread where both are written. */
    private class Target(val displayId: Int, val paneRect: Rect, val width: Int, val height: Int) {
        fun map(at: PaneTouchStream.Point): Pair<Int, Int> =
            DuoScreenLayout.scaleToDisplay(at.x, at.y, paneRect, width, height)
    }

    /** Where each pane's fingers go, fixed while any is down: a pane resized meanwhile must not make them jump. */
    private val targets = HashMap<Int, Target>()

    private fun pressFinger(pointerId: Int, x: Int, y: Int, pane: DuoScreenPane): Boolean {
        CarScreenPower.carInput()
        // Panes AutoBridge draws take taps and distances, not fingers.
        if (pane.id in sources) return false
        val joining = fingers.touches(pane.id)
        if (!joining) {
            val displayId = DuoScreenDisplays.displayId(pane.id)
            val size = DuoScreenDisplays.size(pane.id)
            if (displayId < 0 || size == null) return false
            targets[pane.id] = Target(displayId, pane.rect, size.width, size.height)
        }
        val target = targets[pane.id] ?: return false
        val (atX, atY) = target.map(fingers.down(pointerId, x, y, pane))
        waitingMoves.remove(pane.id)
        onInputThread {
            if (!joining) {
                finishDrag()
                finishPinch()
                // One a refused lift left behind would make the app miss this one.
                touch.cancel(target.displayId)
            }
            if (!touch.touchDown(target.displayId, pointerId, atX, atY)) {
                StructuredLog.w(TAG, "Touch on pane ${pane.id} -> display ${target.displayId} refused (privileged=${ops.isAvailable})")
            }
        }
        return true
    }

    /** The newest place of a pane's fingers, while the input thread is still busy with an older one. */
    private class WaitingMove(@Volatile var points: List<PaneTouchStream.Point>) {
        @Volatile var taken = false
    }

    private val waitingMoves = HashMap<Int, WaitingMove>()

    /**
     * Injecting is a call into another process and can take longer than the time between two moves.
     * Only the newest is worth sending then: a queue of old ones is a map trailing behind the finger.
     */
    private fun moveFingers(paneId: Int, points: List<PaneTouchStream.Point>) {
        val target = targets[paneId] ?: return
        waitingMoves[paneId]?.let { waiting ->
            synchronized(waiting) {
                if (!waiting.taken) {
                    waiting.points = points
                    return
                }
            }
        }
        val waiting = WaitingMove(points).also { waitingMoves[paneId] = it }
        onInputThread {
            val newest = synchronized(waiting) {
                waiting.taken = true
                waiting.points
            }
            val mapped = newest.map(target::map)
            touch.touchMove(
                target.displayId, IntArray(newest.size) { newest[it].pointerId },
                IntArray(mapped.size) { mapped[it].first }, IntArray(mapped.size) { mapped[it].second }
            )
        }
    }

    private fun liftFinger(lift: PaneTouchStream.Lift) {
        val paneId = lift.at.paneId
        val target = targets[paneId] ?: return
        // The next move is after this lift, and must not be folded into one queued before it.
        waitingMoves.remove(paneId)
        if (lift.last) targets.remove(paneId)
        val (x, y) = target.map(lift.at)
        val packageName = router?.panes?.pane(paneId)?.packageName
        onInputThread {
            if (!touch.touchUp(target.displayId, lift.at.pointerId, x, y)) touch.cancel(target.displayId)
            // As in forwardTap: a tap on a pane whose app went to the phone brings the app back.
            if (lift.tap && packageName != null && ops.hasTaskOnDisplay(target.displayId) == false) {
                StructuredLog.i(TAG, "Tap on empty pane $paneId ($packageName); relaunched=${reload(paneId)}")
            }
        }
    }

    private fun cancelFingers() {
        if (fingers.isEmpty) return
        val held = targets.values.map { it.displayId }
        forgetFingers()
        onInputThread { held.forEach(touch::cancel) }
    }

    private fun forgetFingers() {
        fingers.clear()
        targets.clear()
        waitingMoves.clear()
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
        val displayId = DuoScreenDisplays.displayId(paneId)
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
            CarScreenPower.carInput()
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
            if (CarLook.current() != drawnLook) {
                refreshChrome()
                paintNavigation()
            }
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
            railSide = DuoScreenStore.railSide(context),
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
        val now = SystemClock.uptimeMillis()
        // Covers a new session, whose router starts with no active pane.
        focusFade.moveTo(active.lastTouchedPaneId, now, animate = false)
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
            setup = setupNotice(panes),
            blockedPanes = blockedPanes(panes),
            focusLevels = focusFade.levels(now)
        )
        drawnFrame = frame
        drawnOver = sourcesOver(active)
        showFrame(frame)
    }

    private fun showFrame(frame: ChromeFrame) {
        val renderer = chromeRenderer
        val over = drawnOver
        compositor.setOverlay { canvas: Canvas ->
            over?.let(canvas::drawPicture)
            renderer.draw(canvas, frame)
        }
    }

    /** What the overlay shows now, so that moving the active mark repaints it without laying it out again. */
    private var drawnFrame: ChromeFrame? = null
    private var drawnOver: Picture? = null
    private val focusFade = FocusFade()

    private val focusTick = object : Runnable {
        override fun run() {
            val frame = drawnFrame ?: return
            if (!running) return
            val now = SystemClock.uptimeMillis()
            showFrame(frame.copy(focusedPaneId = focusFade.target, focusLevels = focusFade.levels(now)).also { drawnFrame = it })
            if (focusFade.running(now)) mainHandler.postDelayed(this, FOCUS_FRAME_MS)
        }
    }

    override fun onFocusChanged(paneId: Int) {
        // "Remove animations" on the phone holds here too.
        focusFade.moveTo(paneId, SystemClock.uptimeMillis(), ValueAnimator.areAnimatorsEnabled())
        mainHandler.removeCallbacks(focusTick)
        focusTick.run()
    }

    /**
     * What the sources paint over their own panes, recorded here because it is played back on the
     * GL thread. Kept out of any pane lying on top of theirs (a picture-in-picture tile).
     */
    private fun sourcesOver(active: DuoScreenInputRouter): Picture? {
        if (sources.isEmpty()) return null
        val picture = Picture()
        val canvas = picture.beginRecording(sessionBounds?.width ?: return null, sessionBounds?.height ?: return null)
        val stacked = active.panes.panes
        stacked.forEachIndexed { index, pane ->
            val session = sources[pane.id] ?: return@forEachIndexed
            canvas.save()
            canvas.clipRect(pane.rect.left, pane.rect.top, pane.rect.right, pane.rect.bottom)
            stacked.drop(index + 1).forEach { above ->
                canvas.clipOutRect(above.rect.left, above.rect.top, above.rect.right, above.rect.bottom)
            }
            session.drawOver(canvas, pane.rect)
            canvas.restore()
        }
        picture.endRecording()
        return picture
    }

    /**
     * The card over the panes while neither Shizuku nor root is ready, or null. While it shows,
     * [backendPoll] keeps looking, so granting access on the phone fills the panes without the
     * driver having to leave Duo Screen and come back.
     */
    private fun setupNotice(panes: List<DuoScreenPane>): SetupNotice? {
        mainHandler.removeCallbacks(backendPoll)
        if (ops.isAvailable) return null
        // Sources run without any of this; with no app beside them there is nothing to set up.
        if (sources.isNotEmpty() && panes.none { needsBackend(it) }) return null
        mainHandler.postDelayed(backendPoll, BACKEND_POLL_MS)
        // Said as the one step that is missing, so "Shizuku stopped after a reboot" does not read
        // like "Shizuku was never set up".
        val step = DuoScreenOps.setupStep(context)
        shownSetupStep = step
        val (title, body) = setupText(step)
        // Beside a working source the card would cover its picture; the app's own pane says it.
        if (sources.isNotEmpty()) return null
        return SetupNotice(
            title = context.getString(title),
            body = context.getString(body),
            apps = panes.mapNotNull { it.packageName }.distinct().map(::appFor)
        )
    }

    private fun needsBackend(pane: DuoScreenPane) =
        pane.packageName != null && !DuoPaneSources.isSource(pane.packageName)

    private fun setupText(step: DuoScreenOps.SetupStep?): Pair<Int, Int> = when (step) {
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
        protectedPanes(panes) + waitingPanes(panes)

    /** App panes that cannot start beside a source because Shizuku or root is not ready. */
    private fun waitingPanes(panes: List<DuoScreenPane>): Map<Int, BlockedPaneNotice> {
        if (sources.isEmpty() || ops.isAvailable) return emptyMap()
        val (title, body) = setupText(DuoScreenOps.setupStep(context))
        return panes.filter(::needsBackend).associate { pane ->
            pane.id to BlockedPaneNotice(context.getString(title), context.getString(body), appFor(pane.packageName))
        }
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
        if (DuoPaneSources.isSource(packageName)) {
            val source = DuoPaneSources.find(packageName)
                ?: return PaneApp(context.getString(R.string.duo_screen_pane_empty), null)
            return PaneApp(source.label(), iconBitmap { checkNotNull(source.icon()) })
        }
        val self = DuoScreenSelfPane.isSelf(packageName, context.packageName)
        val key = if (self && desktop) "$packageName#desktop" else packageName
        appInfo[key]?.let { return it }
        val pm = context.packageManager
        val loaded = if (self) {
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
        // A button's point is negative and stays so; the area's corner is taken off a real one only.
        val onSurface = focusX >= 0 && focusY >= 0
        router?.onScale(if (onSurface) focusX - areaLeft else -1, if (onSurface) focusY - areaTop else -1, scaleFactor)
        mainHandler.removeCallbacks(endPinch)
        mainHandler.postDelayed(endPinch, PINCH_HOLD_MS)
    }

    private val endPinch = Runnable { router?.endPinch() }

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
        navPanel.stop()
        saveLayout()
        running = false
        selectedPaneId = null
        toolbarOpen = false
        mainHandler.removeCallbacksAndMessages(null)
        drawnLook = null
        chromeRefreshPosted = false
        loggedSeam = null
        forgetFingers()
        debouncer.cancelAll()
        pendingSizes.clear()
        releaseInputThread()
        unregisterWakeReceiver()
        recalledAtScreenOff.clear()
        sources.values.forEach { it.close() }
        sources.clear()
        router?.panes?.panes?.forEach { pane ->
            compositor.removePane(pane.id)
            DuoScreenDisplays.release(pane.id)
        }
        router = null
        sessionBounds = null
        compositor.stopBlocking()
        CarScreenPower.sessionEnded()
        // Clear the Duo-active media gate ONLY on real teardown, never on restart()'s internal
        // stop(): restart() leaves tearingDown false so the flag stays true across a live rebuild;
        // a true teardown (release()/harness) sets it true so the flag drops exactly once.
        if (tearingDown) DuoSessionState.sessionEnded()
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
            handler.removeCallbacks(pinchIdle)
            handler.post {
                drag = null
                pinch = null
                touch.cancelAll()
            }
            inputThread?.quitSafely()
        }
        inputHandler = null
        inputThread = null
    }

    // --- DuoScreenInputPort ---

    override fun forwardTap(paneId: Int, localX: Int, localY: Int) {
        CarScreenPower.carInput()
        sources[paneId]?.let { return it.tap(localX, localY) }
        val displayId = DuoScreenDisplays.displayId(paneId)
        if (displayId < 0) {
            StructuredLog.w(TAG, "Tap on pane $paneId dropped: it has no display")
            return
        }
        val pane = router?.panes?.pane(paneId) ?: return
        val size = DuoScreenDisplays.size(paneId) ?: return
        // The router hands over pane-local surface pixels; the display may be running at another
        // size, in which case the image is stretched and the touch has to be stretched with it.
        val (x, y) = DuoScreenLayout.scaleToDisplay(localX, localY, pane.rect, size.width, size.height)
        // Geometry is read here, on the caller's thread, where the pane set and the displays are
        // written; only the injection itself goes to the input thread.
        onInputThread {
            finishDrag()
            finishPinch()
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
        CarScreenPower.carInput()
        sources[paneId]?.let { return it.scroll(dx, dy) }
        val displayId = DuoScreenDisplays.displayId(paneId)
        val pane = router?.panes?.pane(paneId) ?: return
        if (displayId < 0) return
        // Centre and distance both belong to the display's coordinate space, not the pane rect's;
        // see DuoScreenLayout.scaleToDisplay.
        val size = DuoScreenDisplays.size(paneId) ?: return
        val centreX = size.width / 2
        val centreY = size.height / 2
        val (scrollX, scrollY) =
            DuoScreenLayout.scaleDeltaToDisplay(dx, dy, pane.rect, size.width, size.height)
        onInputThread {
            // The host reports a pinch as a scroll too; two fingers are already down for it.
            if (pinch != null) return@onInputThread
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
        CarScreenPower.carInput()
        // Its drags already moved it all the way.
        if (paneId in sources) return
        onInputThread {
            if (pinch != null) return@onInputThread
            if (drag?.paneId == paneId) finishDrag()
            else mainHandler.post { forwardScroll(paneId, velocityX / 8, velocityY / 8) }
        }
    }

    private class Pinch(val paneId: Int, val displayId: Int, var fingers: PinchFingers)

    /** Only ever touched on the input thread, like [drag]. */
    private var pinch: Pinch? = null
    private val pinchIdle = Runnable { finishPinch() }

    private fun finishPinch() {
        inputHandler?.removeCallbacks(pinchIdle)
        val active = pinch ?: return
        pinch = null
        val (first, second) = active.fingers.points()
        touch.touchUp(active.displayId, SECOND_POINTER_ID, second.first, second.second)
        touch.touchUp(active.displayId, DuoScreenTouchController.POINTER_ID, first.first, first.second)
    }

    private fun startPinch(paneId: Int, displayId: Int, fingers: PinchFingers): Pinch? {
        val (first, second) = fingers.points()
        if (!touch.touchDown(displayId, DuoScreenTouchController.POINTER_ID, first.first, first.second)) return null
        if (!touch.touchDown(displayId, SECOND_POINTER_ID, second.first, second.second)) {
            touch.cancel(displayId)
            return null
        }
        return Pinch(paneId, displayId, fingers).also { pinch = it }
    }

    /**
     * A pinch is replayed as two fingers either side of the point the host reports, moved apart or
     * together by each step's factor and along with that point, and lifted once the steps stop.
     */
    override fun forwardScale(paneId: Int, localX: Int, localY: Int, factor: Float) {
        CarScreenPower.carInput()
        // Sources zoom themselves, if at all.
        if (paneId in sources) return
        val displayId = DuoScreenDisplays.displayId(paneId)
        val pane = router?.panes?.pane(paneId) ?: return
        val size = DuoScreenDisplays.size(paneId) ?: return
        if (displayId < 0) return
        val (x, y) = DuoScreenLayout.scaleToDisplay(localX, localY, pane.rect, size.width, size.height)
        onInputThread {
            finishDrag()
            if (pinch?.let { it.paneId != paneId || it.displayId != displayId } == true) finishPinch()
            var active = pinch ?: startPinch(paneId, displayId, PinchFingers.start(x, y, size.width, size.height, factor)) ?: return@onInputThread
            var next = active.fingers.step(x, y, factor)
            if (next == null) {
                // No room left to spread or close: lift and take hold again, as a hand does.
                finishPinch()
                active = startPinch(paneId, displayId, PinchFingers.start(x, y, size.width, size.height, factor)) ?: return@onInputThread
                next = active.fingers.step(x, y, factor) ?: active.fingers.furthest(factor)
            }
            // In small moves: an app ignores the first few pixels, and a zoom button's single step is one jump.
            val from = active.fingers
            for (part in 1..PINCH_MOVES) {
                val fingers = from.towards(next, part / PINCH_MOVES.toFloat())
                val (first, second) = fingers.points()
                if (!touch.touchMove(displayId, PINCH_IDS, intArrayOf(first.first, second.first), intArrayOf(first.second, second.second))) break
                active.fingers = fingers
            }
            inputHandler?.let { handler ->
                handler.removeCallbacks(pinchIdle)
                handler.postDelayed(pinchIdle, DRAG_IDLE_MS)
            }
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
            sources[paneId]?.let { return@forEach it.resize(rect) }
            // A pane that was dragged but not resized has nothing to commit, and committing it
            // anyway is a configuration change the hosted app answers with a blank relayout —
            // the blink after every move. Only a real size change goes through.
            if (!DuoScreenDisplays.needsResize(paneId, rect.width, rect.height, paneDpi)) return@forEach
            compositor.commitSize(paneId, rect.width, rect.height)
            DuoScreenDisplays.resize(paneId, rect.width, rect.height, paneDpi)
            StructuredLog.i(TAG, "Pane $paneId committed ${rect.width}x${rect.height}")
        }
        saveLayout()
        if (pendingSizes.isNotEmpty()) {
            mainHandler.postDelayed(commitPoll, if (router?.divider != null) DIVIDER_QUIET_PERIOD_MS else QUIET_PERIOD_MS)
        }
    }
}
