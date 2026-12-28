package dev.autobridge.navigation.route

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import dev.autobridge.R
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.i18n.AppLocale
import dev.autobridge.ui.AutoBridgeDesign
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
        val routeMap = runCatching { RouteMap(this, texture = false) }.getOrElse {
            android.widget.Toast.makeText(this, R.string.route_map_failed, android.widget.Toast.LENGTH_LONG).show()
            return finish()
        }
        map = routeMap
        routeMap.onLongPress = { point ->
            setResult(RESULT_OK, Intent().putExtra(EXTRA_LAT, point.lat).putExtra(EXTRA_LON, point.lon))
            finish()
        }
        routeMap.applyStyle(HomeDashboardLook.current().palette)
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        fun label(text: String, size: Float, radius: Int) = TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(AutoBridgeDesign.TEXT)
            background = AutoBridgeDesign.surface(context, AutoBridgeDesign.SURFACE, radius)
        }
        val root = FrameLayout(this)
        root.addView(routeMap.view, FrameLayout.LayoutParams(-1, -1))
        root.addView(label(getString(R.string.route_pick_hint), 16f, 24).apply {
            setPadding(dp(18), dp(14), dp(18), dp(14))
            elevation = dp(3).toFloat()
        }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(12), dp(8), dp(12), 0) })
        root.addView(label(MapStyle.ATTRIBUTION, 10f, 4).apply { setPadding(dp(4), 0, dp(4), 0) },
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))
        root.addView(AutoBridgeDesign.pill(this, getString(R.string.route_recenter)) { routeMap.recenter() }.apply { minimumHeight = dp(52) },
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(12), dp(28)) })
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
