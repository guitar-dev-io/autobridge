package dev.autobridge.navigation.provider

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import dev.autobridge.R
import dev.autobridge.i18n.AppLocale
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.SettingsUi

/** Navigation settings > Navigation app: which app guides a trip, and whether it is ready. */
class NavigationProviderActivity : Activity() {

    companion object {
        fun intent(context: Context): Intent = Intent(context, NavigationProviderActivity::class.java)

        fun label(provider: MapsProvider): Int = when (provider) {
            MapsProvider.AUTOBRIDGE -> R.string.provider_autobridge
            MapsProvider.GOOGLE_MAPS -> R.string.provider_google_maps
        }

        fun status(status: ProviderStatus): Int = when (status) {
            ProviderStatus.NOT_INSTALLED -> R.string.provider_status_not_installed
            ProviderStatus.AVAILABLE -> R.string.provider_status_available
            ProviderStatus.RUNNING -> R.string.provider_status_running
            ProviderStatus.ERROR -> R.string.provider_status_error
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        super.onCreate(savedInstanceState)
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
    }

    /** Apps are installed and removed elsewhere, so what is there is read again on the way back. */
    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val body = AutoBridgeDesign.body(this)
        fun add(view: View) = body.addView(view, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = (14 * resources.displayMetrics.density).toInt()
        })
        val chosen = NavigationProviders.chosen(this)

        add(SettingsUi.group(this, getString(R.string.provider_group), MapsProvider.entries.map { provider ->
            val status = NavigationProviders.status(this, provider)
            val name = (if (provider == chosen) "● " else "○ ") + getString(label(provider))
            val caption = if (status == ProviderStatus.ERROR) R.string.provider_retry else caption(provider)
            SettingsUi.choiceRow(this, name, getString(status(status)), getString(caption)) { pick(provider, status) }
        }))
        val inUse = NavigationProviders.effective(this)
        if (inUse != chosen) add(SettingsUi.card(this, listOf(SettingsUi.captionRow(this,
            getString(R.string.provider_in_use, getString(label(inUse))), getString(R.string.provider_in_use_caption)))))

        AutoBridgeDesign.showPage(this, AutoBridgeDesign.page(
            context = this,
            header = AutoBridgeDesign.header(context = this, title = getString(R.string.provider_title), subtitle = null, onBack = { finish() }),
            body = body,
            applyInsets = true
        ))
    }

    /** A provider that is not ready can still be chosen: trips go to AutoBridge until it is. */
    private fun pick(provider: MapsProvider, status: ProviderStatus) {
        if (status == ProviderStatus.ERROR) NavigationProviders.retry(this, provider)
        NavigationProviders.choose(this, provider)
        render()
    }

    private fun caption(provider: MapsProvider) = when (provider) {
        MapsProvider.AUTOBRIDGE -> R.string.provider_autobridge_caption
        MapsProvider.GOOGLE_MAPS -> R.string.provider_google_maps_caption
    }
}
