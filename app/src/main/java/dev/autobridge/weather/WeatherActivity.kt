package dev.autobridge.weather

import dev.autobridge.R
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import dev.autobridge.i18n.AppLocale
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.stack

/**
 * Phone home for the Weather section: the current snapshot for the saved place, a refresh action,
 * and a search box to change the place. No account, no API key — Open-Meteo's keyless endpoints
 * back both the geocoding search and the forecast (see [WeatherClient]).
 */
class WeatherActivity : Activity() {

    companion object {
        fun intent(context: Context): Intent = Intent(context, WeatherActivity::class.java)
    }

    private val accent: Int get() = dev.autobridge.settings.ScreenAppearance.readable(dev.autobridge.library.HomeSection.WEATHER.accent)

    private var searchQuery = ""
    private var searchResults: List<WeatherPlace> = emptyList()
    private var searching = false

    /** Applies the Settings &gt; Language choice; see [AppLocale.rebase]. */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // System and Auto modes depend on night mode and the clock, which may have moved on.
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
        render()
        refresh(forceRefresh = false)
    }

    private fun refresh(forceRefresh: Boolean) {
        WeatherRepository.load(this, forceRefresh) { render() }
    }

    private fun render() {
        val place = WeatherLocationStore.place(this)
        val body = AutoBridgeDesign.body(this)

        if (place == null) {
            body.stack(
                AutoBridgeDesign.emptyState(
                    context = this,
                    title = getString(R.string.weather_no_location),
                    message = getString(R.string.weather_no_location_caption),
                    accent = accent
                ),
                gap = 16
            )
        } else {
            body.stack(weatherCard(place), gap = 16)
            body.stack(
                AutoBridgeDesign.pill(this, getString(R.string.weather_refresh), accent = accent) { refresh(forceRefresh = true) },
                gap = 20
            )
        }

        body.stack(AutoBridgeDesign.sectionLabel(this, getString(R.string.weather_change_location)), gap = 8)
        body.stack(
            AutoBridgeDesign.searchField(
                context = this,
                hint = getString(R.string.weather_search_hint),
                initial = searchQuery
            ) { text ->
                searchQuery = text
                searching = text.isNotBlank()
                if (text.isBlank()) {
                    searchResults = emptyList()
                    render()
                } else {
                    WeatherRepository.search(text) { places ->
                        if (searchQuery == text) {
                            searchResults = places
                            searching = false
                            render()
                        }
                    }
                }
            },
            gap = 8
        )
        when {
            searching -> body.stack(AutoBridgeDesign.sectionLabel(this, getString(R.string.weather_searching)))
            searchResults.isNotEmpty() -> searchResults.forEach { candidate ->
                body.stack(
                    AutoBridgeDesign.contentRow(
                        context = this,
                        title = candidate.name,
                        subtitle = listOfNotNull(candidate.admin1, candidate.country).joinToString(", "),
                        accent = accent,
                        trailing = "›"
                    ) { selectPlace(candidate) }
                )
            }
        }

        AutoBridgeDesign.showPage(
            this,
            AutoBridgeDesign.page(
                context = this,
                header = AutoBridgeDesign.header(
                    context = this,
                    title = getString(R.string.weather_title),
                    subtitle = place?.displayName ?: getString(R.string.weather_not_set),
                    onBack = { finish() }
                ),
                body = body
            )
        )
    }

    private fun selectPlace(place: WeatherPlace) {
        WeatherLocationStore.setPlace(this, place)
        WeatherRepository.invalidate()
        searchQuery = ""
        searchResults = emptyList()
        render()
        refresh(forceRefresh = true)
    }

    private fun weatherCard(place: WeatherPlace): View {
        val cached = WeatherRepository.cachedSnapshot()
        val subtitle = when {
            cached != null && cached.place == place -> {
                val temp = "${cached.temperatureC.roundToDisplay()}°C"
                val range = if (cached.todayHighC != null && cached.todayLowC != null) {
                    " · " + getString(R.string.weather_high_low, cached.todayHighC.roundToDisplay(), cached.todayLowC.roundToDisplay())
                } else ""
                "$temp · ${getString(cached.conditionRes)}$range"
            }
            else -> getString(R.string.weather_loading)
        }
        return AutoBridgeDesign.contentRow(
            context = this,
            title = place.displayName,
            subtitle = subtitle,
            accent = accent,
            badgeIcon = R.drawable.ic_tile_weather,
            trailing = null
        ) { refresh(forceRefresh = true) }
    }

    private fun Double.roundToDisplay(): Int = Math.round(this).toInt()
}
