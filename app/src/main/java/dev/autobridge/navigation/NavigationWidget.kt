package dev.autobridge.navigation

import android.content.Context
import androidx.car.app.CarContext
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.navigation.route.LocationFeed
import dev.autobridge.speed.SpeedManager
import dev.autobridge.ui.AppFonts
import kotlinx.coroutines.flow.Flow

/** The app side of the widget: today's theme and speed for the car surfaces. */
object NavigationWidget {
    fun install(context: Context) {
        NavSettings.restore(context)
        NavSpeed.open = { host -> speedFeed(host as CarContext) }
    }

    /** The same look the car home is drawn with, so a theme change reaches the widget with it. */
    internal fun theme(look: HomeDashboardLook = HomeDashboardLook.current()) = NavWidgetTheme(
        palette = look.palette,
        iconStyle = look.iconStyle,
        textScale = look.textScale,
        regular = AppFonts.regular() ?: android.graphics.Typeface.DEFAULT,
        bold = AppFonts.bold() ?: android.graphics.Typeface.DEFAULT_BOLD
    )

    fun speedKmh(): Float? = LocationFeed.simulated?.speedMps?.times(3.6f) ?: SpeedManager.speed.value.takeIf { it.valid }?.kmh

    private fun speedFeed(carContext: CarContext) = object : NavSpeed.Feed {
        private val subscription = SpeedManager.acquire(carContext)
        override fun kmh(): Float? = speedKmh()
        override val changes: Flow<*> = SpeedManager.speed
        override fun close() = subscription.close()
    }
}
