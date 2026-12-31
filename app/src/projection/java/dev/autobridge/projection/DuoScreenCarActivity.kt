package dev.autobridge.projection

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.google.android.apps.auto.sdk.CarActivity
import com.google.android.apps.auto.sdk.SearchCallback
import com.google.android.apps.auto.sdk.SearchController
import com.google.android.apps.auto.sdk.SearchItem
import dev.autobridge.R
import dev.autobridge.duoscreen.DuoScreenController
import dev.autobridge.duoscreen.DuoScreenHost
import dev.autobridge.duoscreen.input.DuoScreenWindowTouch
import dev.autobridge.duoscreen.layout.DuoScreenPreset
import dev.autobridge.duoscreen.phone.PaneChoice
import dev.autobridge.duoscreen.system.DuoScreenOps
import dev.autobridge.logging.StructuredLog
import dev.autobridge.mirror.MirrorSurfaceOwnership
import dev.autobridge.projection.desktop.KeyboardTypingGate
import dev.autobridge.safety.ParkingStateStore
import dev.autobridge.safety.SafetyEnforcement
import kotlin.concurrent.thread

/**
 * "Multi-app Touch": the Duo Screen session on the projection route, as an Android Auto app of its
 * own.
 *
 * Why it exists beside the Multi-app screen inside AutoBridge: there the car library hands over
 * finished gestures, a swipe without where it was and nothing at all as the finger goes down, so a
 * swipe can only go to the pane last tapped. A projection activity's views get the fingers
 * themselves, and the pane under them becomes active, and is driven, from the first touch.
 *
 * It is the same one session ([DuoScreenHost]): panes opened in either are there in the other.
 *
 * Not an [android.app.Activity], so it has no window to put a dialog on: the app list is a view in
 * its own layout, and typing uses the car host's search box.
 */
class DuoScreenCarActivity : CarActivity() {
    private companion object {
        const val TAG = "AutoBridgeDuoTouch"
    }

    private var controller: DuoScreenController? = null
    private var touch: DuoScreenWindowTouch? = null
    private var root: FrameLayout? = null
    private var surface: SurfaceView? = null
    private var notice: TextView? = null
    private var picker: View? = null
    private var search: SearchController? = null
    private var typingPane = 0
    private var attached = false

    private val parkingListener: (ParkingStateStore.State) -> Unit = { root?.post { applyGate() } }

    private val chrome = object : DuoScreenController.ChromeListener {
        override fun onPresetChanged(preset: DuoScreenPreset) = toast(preset.label(this@DuoScreenCarActivity))
        override fun onChangeAppRequested(paneId: Int) = pickApp(paneId)
        override fun onMessage(text: String) = toast(text)
        override fun onKeyboardRequested(paneId: Int) = type(paneId)
    }

    private val searchCallback = object : SearchCallback() {
        override fun onSearchTextChanged(text: String) = Unit
        override fun onSearchItemSelected(item: SearchItem) = Unit
        override fun onSearchSubmitted(query: String): Boolean {
            if (KeyboardTypingGate.allowed()) controller?.typeText(typingPane, query)
            searchBox("stop") { stopSearch() }
            searchBox("hide") { hideSearchBox() }
            return true
        }

        override fun onSearchStop() = searchBox("hide") { hideSearchBox() }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The host relays out its panels as navigation comes and goes; that must not end the session.
        setIgnoreConfigChanges(-1)
        carUiController.statusBarController.hideAppHeader()
        carUiController.menuController.hideMenuButton()
        // The callback first: every search box call throws until there is one.
        search = runCatching { carUiController.searchController }.getOrNull()
        searchBox("callback") { setSearchCallback(searchCallback) }
        searchBox("hide") { hideSearchBox() }

        val view = SurfaceView(this)
        view.holder.addCallback(surfaceCallback)
        view.setOnTouchListener { _, event -> attached && allowed() && touch?.onTouchEvent(event) == true }
        val blocked = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.BLACK)
            textSize = 20f
            gravity = Gravity.CENTER
            setText(R.string.duo_window_parked_only)
        }
        surface = view
        notice = blocked
        root = FrameLayout(this).apply {
            addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(blocked, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        setContentView(root)
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = Unit

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            val active = controller ?: return
            attached = active.start(holder.surface, width, height, resources.displayMetrics.densityDpi, listOf(null, null))
            StructuredLog.i(TAG, "Surface ${width}x$height attached=$attached")
            if (attached) active.applyStoredSettings()
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            // Unless AutoBridge's own Multi-app screen has already taken the session over.
            if (attached && MirrorSurfaceOwnership.isOwner(this@DuoScreenCarActivity)) controller?.detach()
            attached = false
        }
    }

    override fun onStart() {
        super.onStart()
        // The template screen gives the session up only while it owns the car's surface, so taking it
        // here keeps that screen's late goodbye from detaching the panes this one just took.
        MirrorSurfaceOwnership.claim(this)
        // Asked for again: a screen left long enough comes back to a session that has ended.
        val active = DuoScreenHost.controller(this)
        controller = active
        touch = DuoScreenWindowTouch(this, active)
        active.chromeListener = chrome
        DuoScreenOps.prepare(this) { DuoScreenHost.onBackendReady() }
        ParkingStateStore.addListener(parkingListener)
        applyGate()
    }

    override fun onStop() {
        ParkingStateStore.removeListener(parkingListener)
        super.onStop()
    }

    private fun allowed() = SafetyEnforcement.gateParked(ParkingStateStore.isParked)

    private fun applyGate() {
        val ok = allowed()
        if (!ok) closePicker()
        surface?.visibility = if (ok) View.VISIBLE else View.INVISIBLE
        notice?.visibility = if (ok) View.GONE else View.VISIBLE
    }

    /** Up at once, filled when the package manager has named every app: that takes a second or two. */
    private fun pickApp(paneId: Int) {
        val host = root ?: return
        if (!allowed()) return
        closePicker()
        var choices = emptyList<PaneChoice>()
        val title = TextView(this).apply {
            text = getString(dev.autobridge.duoscreen.R.string.duo_pick_title, paneId + 1)
            setTextColor(Color.WHITE)
            textSize = 22f
            setPadding(32, 24, 32, 24)
        }
        val names = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                super.getView(position, convertView, parent).also { (it as? TextView)?.setTextColor(Color.WHITE) }
        }
        // First, not last: Android Auto gives a projection app no Back button.
        names.add(getString(android.R.string.cancel))
        val list = ListView(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            addHeaderView(title, null, false)
            adapter = names
            setOnItemClickListener { _, _, position, _ ->
                val row = position - headerViewsCount
                if (row < 0) return@setOnItemClickListener
                closePicker()
                choices.getOrNull(row - 1)?.let {
                    it.choose()
                    controller?.applyStoredSettings()
                }
            }
        }
        picker = list
        host.addView(list, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        thread(name = "duo-pane-choices") {
            val found = PaneChoice.all(applicationContext, paneId)
            host.post {
                if (picker !== list) return@post
                choices = found
                names.addAll(found.map { it.label })
            }
        }
    }

    private fun closePicker(): Boolean {
        val open = picker ?: return false
        picker = null
        root?.removeView(open)
        return true
    }

    private fun type(paneId: Int) {
        if (!KeyboardTypingGate.allowed()) return toast(getString(KeyboardTypingGate.refusalMessage()))
        typingPane = paneId
        searchBox("open") {
            setSearchHint(getString(dev.autobridge.duoscreen.R.string.duo_keyboard_hint, paneId + 1))
            showSearchBox()
            startSearch("")
        }
    }

    /** The host's box throws when the host has none to give; that costs typing, not the screen. */
    private fun searchBox(what: String, call: SearchController.() -> Unit) {
        runCatching { search?.call() }.onFailure { StructuredLog.w(TAG, "search box $what failed: ${it.message}") }
    }

    override fun onBackPressed() {
        if (!closePicker()) super.onBackPressed()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        if (MirrorSurfaceOwnership.release(this)) {
            controller?.chromeListener = null
            DuoScreenHost.onScreenGone()
        }
        controller = null
        root = null
        search = null
        super.onDestroy()
    }
}
