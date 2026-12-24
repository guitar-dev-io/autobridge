package dev.autobridge.car

import android.content.Context
import dev.autobridge.R
import dev.autobridge.obd.Gauge
import dev.autobridge.obd.GaugeCatalog
import dev.autobridge.obd.GaugeFormat
import dev.autobridge.obd.GaugeLabels
import dev.autobridge.obd.GaugeSpec
import dev.autobridge.obd.ObdConnection
import dev.autobridge.obd.ObdSettings
import dev.autobridge.obd.ObdState
import dev.autobridge.obd.Zone

/**
 * The car's own readings on the home: a few numbers to glance at, opening the gauges when tapped.
 *
 * Which ones follows the vehicle profile: only gauges it has, so a car without a gearbox oil
 * reading shows engine oil instead of a place that never fills.
 */
internal data class HomeVehicleLine(
    val readings: List<Reading>,
    /** What to say in place of the numbers while there are none, e.g. "Connecting…". */
    val status: String,
    /** The numbers are made up (demo mode), which every screen showing them has to say. */
    val demo: Boolean
) {
    data class Reading(val name: String, val value: String, val unit: String, val zone: Zone)

    companion object {
        const val MAX = 4

        /** An adapter is set up (or demo mode is on), so the readings get a place on the home. */
        fun isWanted(context: Context): Boolean =
            ObdSettings.adapter(context) != null || ObdConnection.state.value.demo

        /** The gauges to show out of the ones the car's profile has ([available]), most useful first. */
        fun choose(available: Collection<Gauge>): List<Gauge> {
            val oil = listOf(Gauge.ATF, Gauge.OIL_TEMP).firstOrNull { it in available }
            return listOfNotNull(Gauge.COOLANT, oil, Gauge.BATTERY, Gauge.SPEED, Gauge.FUEL_LEVEL, Gauge.LOAD)
                .filter { it in available }
        }

        fun read(context: Context, nowMs: Long): HomeVehicleLine {
            val state = ObdConnection.state.value
            val telemetry = ObdConnection.telemetry.value
            val imperial = ObdSettings.imperial(context)
            val readings = choose(GaugeCatalog.gauges()).mapNotNull { gauge ->
                val value = telemetry.value(gauge, nowMs) ?: return@mapNotNull null
                Reading(
                    GaugeLabels.text(context, gauge),
                    GaugeFormat.text(gauge, value, imperial),
                    GaugeFormat.unit(gauge, imperial),
                    GaugeSpec.of(gauge).zone(value)
                )
            }.take(MAX)
            val status = when (state.status) {
                ObdState.Status.IDLE -> R.string.obd_status_idle
                ObdState.Status.CONNECTING, ObdState.Status.RETRYING -> R.string.obd_status_connecting
                ObdState.Status.INITIALIZING -> R.string.obd_status_init
                ObdState.Status.LIVE -> R.string.obd_status_live
            }
            return HomeVehicleLine(readings, context.getString(status), state.demo)
        }
    }
}
