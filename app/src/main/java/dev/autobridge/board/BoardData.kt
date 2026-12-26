package dev.autobridge.board

import android.content.Context
import android.os.SystemClock
import dev.autobridge.R
import dev.autobridge.core.state.RecentActivityStore
import dev.autobridge.display.SystemReading
import dev.autobridge.display.SystemStats
import dev.autobridge.fuel.FuelLogStore
import dev.autobridge.fuel.FuelStats
import dev.autobridge.maintenance.MaintenanceStats
import dev.autobridge.maintenance.MaintenanceStore
import dev.autobridge.maintenance.MaintenanceText
import dev.autobridge.mycar.MyCarFacts
import dev.autobridge.navigation.NavConfig
import dev.autobridge.navigation.NavSettings
import dev.autobridge.navigation.NavState
import dev.autobridge.navigation.NavStatus
import dev.autobridge.navigation.Navigation
import dev.autobridge.obd.Gauge
import dev.autobridge.obd.GaugeCatalog
import dev.autobridge.obd.GaugeFormat
import dev.autobridge.obd.GaugeLabels
import dev.autobridge.obd.GaugeSpec
import dev.autobridge.obd.ObdSettings
import dev.autobridge.obd.Telemetry
import dev.autobridge.parking.ParkingStore
import dev.autobridge.trip.TripActivity
import dev.autobridge.trip.TripStore
import dev.autobridge.trip.TripText
import dev.autobridge.weather.WeatherRepository
import java.text.NumberFormat

/** What the Now Playing widget shows. */
data class BoardNowPlaying(
    val title: String,
    val subtitle: String,
    val playing: Boolean,
    val hasPrevious: Boolean,
    val hasNext: Boolean
)

/** A line of text on an information widget, and what goes under it. */
data class BoardFact(val value: String, val detail: String = "", val alert: Boolean = false)

/** Everything the board draws, in one value. A null is "nothing to show", never a made-up figure. */
data class BoardData(
    val telemetry: Telemetry = Telemetry(),
    val nowElapsedMs: Long = 0L,
    val imperial: Boolean = false,
    val speedKmh: Float? = null,
    val nowPlaying: BoardNowPlaying? = null,
    val weather: BoardFact? = null,
    val trip: BoardFact? = null,
    val parking: BoardFact? = null,
    val fuel: BoardFact? = null,
    val maintenance: BoardFact? = null,
    val system: SystemReading? = null,
    val nav: NavState = NavState(),
    val navConfig: NavConfig = NavConfig(),
    /** Most urgent first; empty means no warning bar. */
    val alerts: List<BoardAlert> = emptyList()
)

/**
 * Reads the stores that own each figure. The ones kept as JSON on disk are re-read only every
 * [SLOW_MS], since the board redraws several times a second while a gauge is on it.
 */
class BoardDataReader(private val context: Context) {
    private var slow = BoardData()
    private var slowAt = 0L

    fun read(
        board: WidgetBoard, nowPlaying: BoardNowPlaying?, telemetry: Telemetry, speedKmh: Float?,
        alerts: Boolean
    ): BoardData {
        val now = SystemClock.elapsedRealtime()
        if (slowAt == 0L || now - slowAt >= SLOW_MS) {
            slowAt = now
            val types = board.widgets.map { it.type }.toSet()
            slow = readSlow(if (alerts) types + WidgetType.MAINTENANCE else types)
        }
        return slow.copy(
            telemetry = telemetry,
            nowElapsedMs = now,
            imperial = ObdSettings.imperial(context),
            speedKmh = speedKmh,
            nowPlaying = nowPlaying,
            nav = Navigation.state.value,
            // A trip this app is guiding shows on the board whatever the Google Maps widget's flag says.
            navConfig = NavSettings.current().let { if (Navigation.widgetsOn(it)) it.copy(enabled = true) else it },
            alerts = if (alerts) alerts(telemetry, now) else emptyList()
        )
    }

    private fun alerts(telemetry: Telemetry, now: Long): List<BoardAlert> {
        val imperial = ObdSettings.imperial(context)
        val gauges = BoardAlerts.gauges(
            GaugeCatalog.gauges(), { telemetry.value(it, now) }, { gauge, value -> GaugeSpec.of(gauge).zone(value) }
        ).map { gauge ->
            val value = telemetry.value(gauge, now)!!
            BoardAlert(
                "${GaugeLabels.text(context, gauge)} ${GaugeFormat.text(gauge, value, imperial)} " +
                    GaugeFormat.unit(gauge, imperial),
                gauge
            )
        }
        // Only what is past due: "due soon" would sit on the board for weeks.
        val overdue = slow.maintenance?.takeIf { it.alert }?.let {
            BoardAlert("${it.value} · ${it.detail}", null)
        }
        return gauges + listOfNotNull(overdue)
    }

    /** Forgets the cached figures, so the next [read] fetches them again. */
    fun invalidate() {
        slowAt = 0L
    }

    private fun readSlow(types: Set<WidgetType>): BoardData {
        var data = BoardData()
        if (WidgetType.WEATHER in types) data = data.copy(weather = weather())
        if (WidgetType.TRIP in types) data = data.copy(trip = trip())
        if (WidgetType.PARKING in types) data = data.copy(parking = parking())
        if (WidgetType.FUEL in types) data = data.copy(fuel = fuel())
        if (WidgetType.MAINTENANCE in types) data = data.copy(maintenance = maintenance())
        if (WidgetType.SYSTEM in types) data = data.copy(system = SystemStats.read(context))
        return data
    }

    private fun weather(): BoardFact? {
        // Keeps the shared cache warm; the answer is picked up on a later read.
        WeatherRepository.refreshIfStale(context) { invalidate() }
        val s = WeatherRepository.cachedSnapshot() ?: return null
        return BoardFact(
            "${Math.round(s.temperatureC)}°C",
            context.getString(s.conditionRes) + " · " + s.place.name
        )
    }

    private fun trip(): BoardFact? {
        val trip = TripStore.all(context).firstOrNull() ?: return null
        val odometer = if (trip.active) FuelLogStore.lastOdometer(context) else null
        val bahtPerKm = if (trip.active) TripActivity.currentBahtPerKm(context) else trip.bahtPerKm
        return BoardFact(
            TripText.summary(context, trip, odometer, System.currentTimeMillis()),
            TripText.cost(context, trip, odometer, bahtPerKm).orEmpty()
        )
    }

    private fun parking(): BoardFact? {
        val spot = ParkingStore.get(context) ?: return null
        return BoardFact(RecentActivityStore.relativeAge(context, spot.savedMs, System.currentTimeMillis()), spot.note)
    }

    private fun fuel(): BoardFact? {
        val ev = FuelLogStore.isEv(context)
        return when (val fact = MyCarFacts.fuel(FuelStats.summarize(FuelLogStore.all(context), System.currentTimeMillis()))) {
            is MyCarFacts.Fuel.Average -> {
                val number = NumberFormat.getNumberInstance().apply { minimumFractionDigits = 1; maximumFractionDigits = 1 }
                val unit = context.getString(if (ev) R.string.board_km_per_kwh else R.string.board_km_per_litre)
                BoardFact(number.format(fact.kmPerUnit), unit)
            }
            is MyCarFacts.Fuel.Logged -> BoardFact(context.getString(R.string.board_fill_ups, fact.fillUps))
            MyCarFacts.Fuel.Empty -> null
        }
    }

    private fun maintenance(): BoardFact? {
        val now = System.currentTimeMillis()
        val headline = MyCarFacts.maintenanceHeadline(
            MaintenanceStats.ordered(
                MaintenanceStore.all(context),
                MaintenanceStore.currentOdometer(context),
                now,
                kmPerDay = MaintenanceStore.kmPerDay(context)
            )
        ) ?: return null
        return BoardFact(
            headline.item.name,
            MaintenanceText.standing(context, headline),
            alert = MyCarFacts.maintenanceTone(headline) == MyCarFacts.Tone.ALERT
        )
    }

    companion object {
        private const val SLOW_MS = 5_000L

        /** Made-up readings for the editor's preview, so every widget shows what it will look like. */
        fun sample(context: Context): BoardData {
            val now = SystemClock.elapsedRealtime()
            var telemetry = Telemetry()
            listOf(
                Gauge.RPM to 2100f, Gauge.SPEED to 72f, Gauge.COOLANT to 92f, Gauge.ATF to 88f,
                Gauge.BATTERY to 14.1f, Gauge.LOAD to 38f, Gauge.INTAKE to 38f, Gauge.THROTTLE to 22f,
                Gauge.FUEL_LEVEL to 64f, Gauge.AMBIENT to 31f, Gauge.BARO to 101f, Gauge.MAP to 150f
            ).forEach { (gauge, value) ->
                telemetry = telemetry.with(gauge, value, now).refreshDerived(GaugeCatalog.derived, gauge, now)
            }
            return BoardData(
                telemetry = telemetry,
                nowElapsedMs = now,
                imperial = ObdSettings.imperial(context),
                speedKmh = 72f,
                nowPlaying = BoardNowPlaying(
                    context.getString(R.string.board_sample_title), context.getString(R.string.board_sample_artist),
                    playing = true, hasPrevious = true, hasNext = true
                ),
                weather = BoardFact("31°C", context.getString(R.string.weather_code_partly_cloudy)),
                trip = BoardFact(context.getString(R.string.trip_km, "42") + " · " + context.getString(R.string.trip_minutes, 55L)),
                parking = BoardFact("15:20", context.getString(R.string.board_sample_parking)),
                fuel = BoardFact("14.2", context.getString(R.string.board_km_per_litre)),
                maintenance = BoardFact(context.getString(R.string.board_sample_maintenance)),
                system = SystemStats.read(context),
                nav = NavState(NavStatus.NO_NAVIGATION),
                navConfig = NavSettings.current().copy(enabled = true)
            )
        }
    }
}
