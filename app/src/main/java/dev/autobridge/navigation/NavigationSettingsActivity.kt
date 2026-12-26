package dev.autobridge.navigation

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.View
import dev.autobridge.R
import dev.autobridge.i18n.AppLocale
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.SettingsUi

/** Settings > Navigation widget, reached from the Settings list. */
class NavigationSettingsActivity : Activity() {

    companion object {
        fun intent(context: Context): Intent = Intent(context, NavigationSettingsActivity::class.java)
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        super.onCreate(savedInstanceState)
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
    }

    /** The access grant is changed on an Android screen, so it is read again on the way back. */
    override fun onResume() {
        super.onResume()
        NavigationAccess.refresh(this)
        render()
    }

    private fun change(transform: (NavConfig) -> NavConfig) {
        NavSettings.update(this, transform)
        render()
    }

    private fun toggle(title: Int, caption: Int, on: Boolean, transform: (NavConfig) -> NavConfig): View =
        SettingsUi.switchRow(this, getString(title), getString(caption), checked = on) { change(transform) }

    private fun <T> segments(title: Int, options: List<Pair<T, Int>>, selected: T, pick: (NavConfig, T) -> NavConfig): View =
        SettingsUi.segmentRow(this, getString(title), options.map { it.first to getString(it.second) }, selected) { value ->
            change { pick(it, value) }
        }

    private fun render() {
        val config = NavSettings.current()
        val body = AutoBridgeDesign.body(this)
        val granted = NavigationAccess.granted(this)
        val hasDuoScreen = packageManager.resolveActivity(
            Intent().setClassName(this, "dev.autobridge.projection.DuoScreenSettingsActivity"), 0
        ) != null

        fun add(view: View) = body.addView(view, android.widget.LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = (14 * resources.displayMetrics.density).toInt()
        })

        add(SettingsUi.card(this, listOf(
            toggle(R.string.nav_settings_enable, R.string.nav_settings_enable_caption, config.enabled) { it.copy(enabled = !it.enabled) },
            SettingsUi.valueRow(
                this, getString(R.string.nav_settings_access),
                getString(if (granted) R.string.nav_settings_access_on else R.string.nav_settings_access_off)
            ) { openAccessSettings() },
            SettingsUi.captionRow(this, getString(R.string.nav_settings_provider), NavProviderId.GOOGLE_MAPS.label),
        )))
        add(SettingsUi.card(this, listOf(SettingsUi.captionRow(
            this, getString(R.string.nav_settings_privacy_title), getString(R.string.nav_settings_privacy)
        ))))

        if (config.enabled) {
            val positions = listOf(
                NavPosition.OFF to R.string.nav_position_off, NavPosition.LEFT to R.string.nav_position_left,
                NavPosition.RIGHT to R.string.nav_position_right, NavPosition.TOP to R.string.nav_position_top,
                NavPosition.BOTTOM to R.string.nav_position_bottom
            )
            add(SettingsUi.group(this, getString(R.string.nav_settings_group_layout), buildList {
                add(segments(R.string.nav_settings_dashboard, positions, config.dashboard) { c, v -> c.copy(dashboard = v) })
                if (hasDuoScreen) {
                    add(segments(R.string.nav_settings_duo_position, positions, config.duoScreen) { c, v -> c.copy(duoScreen = v) })
                    add(segments(R.string.nav_settings_duo_size, listOf(
                        NavSize.COMPACT to R.string.nav_size_compact, NavSize.THIRD to R.string.nav_size_third,
                        NavSize.HALF to R.string.nav_size_half
                    ), config.duoSize) { c, v -> c.copy(duoSize = v) })
                }
                add(toggle(R.string.nav_settings_cockpit, R.string.nav_settings_cockpit_caption, config.cockpit) { it.copy(cockpit = !it.cockpit) })
            }))
            add(SettingsUi.group(this, getString(R.string.nav_settings_group_show), listOf(
                segments(R.string.nav_settings_unit, listOf(
                    NavUnit.AUTO to R.string.nav_unit_auto, NavUnit.METRIC to R.string.nav_unit_metric,
                    NavUnit.IMPERIAL to R.string.nav_unit_imperial
                ), config.unit) { c, v -> c.copy(unit = v) },
                toggle(R.string.nav_settings_eta, R.string.nav_settings_eta_caption, config.showEta) { it.copy(showEta = !it.showEta) },
                toggle(R.string.nav_settings_remaining, R.string.nav_settings_remaining_caption, config.showRemaining) { it.copy(showRemaining = !it.showRemaining) },
                toggle(R.string.nav_settings_speed, R.string.nav_settings_speed_caption, config.showSpeed) { it.copy(showSpeed = !it.showSpeed) },
            )))
        }

        setContentView(
            AutoBridgeDesign.page(
                context = this,
                header = AutoBridgeDesign.header(context = this, title = getString(R.string.nav_settings_title), subtitle = null, onBack = { finish() }),
                body = body,
                applyInsets = true
            )
        )
    }

    private fun openAccessSettings() {
        val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
            Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
            ComponentName(this, NavigationListenerService::class.java).flattenToString()
        )
        runCatching { if (android.os.Build.VERSION.SDK_INT >= 30) startActivity(detail) else error("no detail page") }
            .onFailure { runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } }
    }
}
