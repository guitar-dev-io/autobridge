package dev.autobridge.navigation.route

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import dev.autobridge.R
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.i18n.AppLocale
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** The map on the phone: look around, see the route, and hold a finger on a spot to choose it. */
class RouteMapPickerActivity : Activity() {
    private var map: RouteMap? = null
    private val scope = MainScope()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        super.onCreate(savedInstanceState)
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
        val routeMap = runCatching { RouteMap(this) }.getOrElse {
            android.widget.Toast.makeText(this, R.string.route_map_failed, android.widget.Toast.LENGTH_LONG).show()
            return finish()
        }
        map = routeMap
        routeMap.onLongPress = { point ->
            setResult(RESULT_OK, Intent().putExtra(EXTRA_LAT, point.lat).putExtra(EXTRA_LON, point.lon))
            finish()
        }
        routeMap.applyStyle(HomeDashboardLook.current().palette)
        val density = resources.displayMetrics.density
        fun label(text: String) = TextView(this).apply {
            this.text = text
            val look = HomeDashboardLook.current().palette
            setTextColor(look.text)
            setBackgroundColor(look.background)
            val pad = (8 * density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val root = FrameLayout(this)
        root.addView(routeMap.view, FrameLayout.LayoutParams(-1, -1))
        root.addView(label(getString(R.string.route_pick_hint)), FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        root.addView(label(MapStyle.ATTRIBUTION).apply { textSize = 10f }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))
        root.addView(Button(this).apply {
            setText(R.string.route_recenter)
            setOnClickListener { routeMap.recenter() }
        }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { bottomMargin = (28 * density).toInt() })
        root.fitsSystemWindows = true
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        val routeMap = map ?: return
        LocationFeed.acquire(this)
        scope.launch {
            combine(NativeNavigation.session.state, LocationFeed.fix) { state, fix -> state to fix }
                .collect { (state, fix) -> routeMap.render(state, fix) }
        }
    }

    override fun onStop() {
        if (map != null) LocationFeed.release(this)
        scope.coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        map?.destroy()
        map = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_LAT = "lat"
        const val EXTRA_LON = "lon"
    }
}
