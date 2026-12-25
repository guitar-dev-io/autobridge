package dev.autobridge.projection.cluster

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.RectF
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.autobridge.R
import dev.autobridge.aareceiver.NavigationInfo
import dev.autobridge.car.LiveGauges
import dev.autobridge.design.ThemeHolder
import dev.autobridge.obd.ObdSettings
import dev.autobridge.obd.PhoneCompass
import dev.autobridge.ui.AppFonts
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The navigation dashboard: the live cluster map, the next turn and the car's gauges.
 *
 * Side by side on a wide window and stacked on a tall one, with a seam that can be dragged. Turning
 * the phone re-arranges the same views, so the stream goes on. A tap on the map makes it full
 * screen and back.
 */
class NavDashboardActivity : ClusterActivity() {
    companion object {
        fun intent(context: Context) = Intent(context, NavDashboardActivity::class.java)
        private const val MIN_SHARE = 0.3f
        private const val MAX_SHARE = 0.8f
        private const val KEY_FULL = "full"
    }

    private lateinit var root: LinearLayout
    private lateinit var map: NavMapView
    private lateinit var seam: View
    private lateinit var side: LinearLayout
    private lateinit var gauges: GaugesView
    private lateinit var turn: TurnView
    private var share = 0.6f
    private var full = false
    private var scope: CoroutineScope? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        share = ClusterStore.split(this).coerceIn(MIN_SHARE, MAX_SHARE)
        map = NavMapView(this).apply {
            onTap = { setFull(!full) }
            onFallback = ::openMaps
        }
        turn = TurnView(this)
        gauges = GaugesView(this)
        side = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(turn, LinearLayout.LayoutParams(-1, -2))
            addView(gauges, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        seam = seam()
        root = LinearLayout(this).apply {
            setBackgroundColor(ThemeHolder.palette.background)
            addView(map)
            addView(seam)
            addView(side)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
        setFull(savedInstanceState?.getBoolean(KEY_FULL) == true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_FULL, full)
    }

    override fun onStart() {
        super.onStart()
        if (isFinishing) return
        gauges.start()
        scope = MainScope().also { it.launch(Dispatchers.Main.immediate) { ClusterLink.state.collect { state -> turn.show(state.navigation) } } }
    }

    override fun onStop() {
        scope?.cancel()
        scope = null
        if (::gauges.isInitialized) gauges.stop()
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
    }

    private val wide get() = resources.configuration.screenWidthDp > resources.configuration.screenHeightDp

    private fun arrange() {
        root.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        fun part(weight: Float) = if (wide) LinearLayout.LayoutParams(0, -1, weight) else LinearLayout.LayoutParams(-1, 0, weight)
        map.layoutParams = part(if (full) 1f else share)
        side.layoutParams = part(1f - share)
        seam.layoutParams = if (wide) LinearLayout.LayoutParams(dp(24), -1) else LinearLayout.LayoutParams(-1, dp(24))
        (seam as FrameLayout).getChildAt(0).layoutParams =
            FrameLayout.LayoutParams(if (wide) dp(4) else dp(40), if (wide) dp(40) else dp(4), Gravity.CENTER)
        side.visibility = if (full) View.GONE else View.VISIBLE
        seam.visibility = side.visibility
    }

    private fun setFull(on: Boolean) {
        full = on
        setBarsHidden(on)
        arrange()
    }

    private fun seam(): View = FrameLayout(this).apply {
        contentDescription = getString(R.string.cluster_seam_description)
        addView(View(context).apply { background = AutoBridgeDesign.surface(context, AutoBridgeDesign.TEXT_MUTED, 2, exact = true) })
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> true
                MotionEvent.ACTION_MOVE -> {
                    val at = if (wide) view.left + event.x - root.paddingLeft else view.top + event.y - root.paddingTop
                    val length = if (wide) root.width - root.paddingLeft - root.paddingRight else root.height - root.paddingTop - root.paddingBottom
                    if (length > 0) { share = (at / length).coerceIn(MIN_SHARE, MAX_SHARE); arrange() }
                    true
                }
                MotionEvent.ACTION_UP -> { ClusterStore.setSplit(context, share); view.performClick(); true }
                else -> true
            }
        }
    }

    /** The next turn, from the route data the phone sends beside the picture. Gone without a route. */
    private class TurnView(context: Context) : LinearLayout(context) {
        private val arrow = text(40f, true)
        private val distance = text(24f, true)
        private val road = text(16f, false)
        private val arrival = text(14f, false)

        init {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(16), context.dp(10), context.dp(16), context.dp(10))
            addView(arrow, LayoutParams(context.dp(56), -2))
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                addView(distance)
                addView(road)
                addView(arrival)
            }, LayoutParams(0, -2, 1f))
            visibility = GONE
        }

        private fun text(size: Float, bold: Boolean) = TextView(context).apply {
            textSize = size
            maxLines = 2
            setTextColor(if (bold) AutoBridgeDesign.TEXT else AutoBridgeDesign.TEXT_MUTED)
            if (bold) typeface = AppFonts.bold()
        }

        fun show(info: NavigationInfo) {
            visibility = if (info.active) VISIBLE else GONE
            if (!info.active) return
            arrow.text = info.roundaboutExit?.let { "↻$it" } ?: ClusterTexts.arrow(info.turn)
            distance.text = if (info.rerouting) context.getString(R.string.cluster_rerouting) else ClusterTexts.distance(info)
            road.text = info.road ?: info.currentRoad.orEmpty()
            arrival.text = info.arrivalText?.let { context.getString(R.string.cluster_arrival, it) }.orEmpty()
            arrival.visibility = if (info.arrivalText == null) GONE else VISIBLE
        }
    }

    /** The car's gauge page, live. A tap turns the page. */
    private class GaugesView(context: Context) : View(context) {
        private val gauges = LiveGauges(context)
        private val area = RectF()
        private var page = 0
        private val tick = object : Runnable {
            override fun run() { invalidate(); postDelayed(this, FRAME_MS) }
        }

        init { setOnClickListener { page = (page + 1) % ObdSettings.pages(context).size; invalidate() } }

        fun start() { gauges.connect(); PhoneCompass.start(context, this); removeCallbacks(tick); post(tick) }
        fun stop() { removeCallbacks(tick); PhoneCompass.stop(this) }

        override fun onDraw(canvas: Canvas) {
            val density = resources.displayMetrics.density
            area.set(12 * density, 6 * density, width - 12 * density, height - 10 * density)
            if (area.width() > 0 && area.height() > 0) gauges.renderer.draw(canvas, area, gauges.frame(page, density * 0.8f))
        }

        private companion object { const val FRAME_MS = 200L }
    }
}
