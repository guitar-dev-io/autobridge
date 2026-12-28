package dev.autobridge.navigation.route

import android.content.Context
import androidx.core.content.edit
import dev.autobridge.R
import dev.autobridge.fuel.CarVehicleData

/**
 * Battery or fuel on arrival, from what the car itself reports. A car that reports nothing, and a
 * plug-in hybrid that reports both and leaves open which it will use, get no forecast. Only sums of
 * distance and use are kept, on the phone. Main thread only.
 */
internal object TripEnergy {
    private const val PREFS = "autobridge_trip_energy"
    private val learners = HashMap<EnergyKind, EnergyLearner>()
    private var last: LocationFix? = null

    /** Which of the two the car reports, and how much is left; null for neither or both. */
    private fun level(): Pair<EnergyKind, Float>? {
        val battery = CarVehicleData.batteryPercent
        val fuel = CarVehicleData.fuelPercent
        return when {
            battery != null && fuel == null -> EnergyKind.BATTERY to battery
            fuel != null && battery == null -> EnergyKind.FUEL to fuel
            else -> null
        }
    }

    private fun learner(context: Context, kind: EnergyKind) = learners.getOrPut(kind) { EnergyLearner(prefs(context).getString(kind.name, null)) }

    /** Every measured position while something follows it. */
    fun drove(context: Context, fix: LocationFix) {
        val before = last
        last = fix
        if (fix.coarse || before == null || fix.timeMs - before.timeMs !in 1..10_000L) return
        val (kind, percent) = level() ?: return
        val learner = learner(context, kind)
        learner.drove(Geo.distance(before.point, fix.point), (fix.speedMps ?: 0f).toDouble())
        if (learner.level(percent)) prefs(context).edit { putString(kind.name, learner.encode()) }
    }

    fun forecast(context: Context, progress: RouteProgress): Pair<EnergyKind, ArrivalEnergy>? {
        val (kind, percent) = level() ?: return null
        return ArrivalEnergy.forecast(percent, progress.remainingM, progress.remainingSec, learner(context, kind), CarVehicleData.rangeKm)
            ?.let { kind to it }
    }

    /** "Battery on arrival: 34%", or null while there is nothing real to say. */
    fun line(context: Context, state: SessionState): String? {
        if (!RouteSettings.current().arrivalEnergy || state.phase != SessionPhase.ACTIVE) return null
        val (kind, arrival) = forecast(context, state.progress ?: return null) ?: return null
        val battery = kind == EnergyKind.BATTERY
        return context.getString(
            when {
                !arrival.low -> if (battery) R.string.energy_battery_arrival else R.string.energy_fuel_arrival
                battery -> R.string.energy_battery_low
                else -> R.string.energy_fuel_low
            }, arrival.percent
        )
    }

    /** What has been learned, as kilometres by speed at the level now or on a full charge. */
    fun ranges(context: Context): String? {
        val now = level()
        val kind = now?.first ?: EnergyKind.entries.firstOrNull { prefs(context).contains(it.name) } ?: return null
        val known = learner(context, kind).rangeBySpeed(now?.second ?: 100f).filter { it.second != null }
        if (known.isEmpty()) return null
        val lines = known.joinToString("\n") { (band, km) -> context.getString(R.string.energy_range_band, band.first, band.last, km!!.toInt()) }
        return context.getString(if (now == null) R.string.energy_range_full else R.string.energy_range_now) + "\n" + lines
    }

    fun forget(context: Context) {
        learners.clear()
        prefs(context).edit { clear() }
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
