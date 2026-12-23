package dev.autobridge.obd

import android.content.Context
import dev.autobridge.R

/**
 * The name each gauge goes by on screen, shared by the phone and the car. The gauges every built-in
 * profile has are translated (Thai and English); a gauge a profile adds is shown under the label
 * the profile gives it, and one nobody knows under its id.
 */
object GaugeLabels {
    private fun resource(gauge: Gauge): Int? = when (gauge) {
        Gauge.RPM -> R.string.obd_g_rpm
        Gauge.SPEED -> R.string.obd_g_speed
        Gauge.COOLANT -> R.string.obd_g_coolant
        Gauge.ATF -> R.string.obd_g_atf
        Gauge.BOOST -> R.string.obd_g_boost
        Gauge.BATTERY -> R.string.obd_g_battery
        Gauge.LOAD -> R.string.obd_g_load
        Gauge.INTAKE -> R.string.obd_g_intake
        Gauge.MAP -> R.string.obd_g_map
        Gauge.BARO -> R.string.obd_g_baro
        Gauge.THROTTLE -> R.string.obd_g_throttle
        Gauge.FUEL_LEVEL -> R.string.obd_g_fuel
        Gauge.AMBIENT -> R.string.obd_g_ambient
        Gauge.OIL_TEMP -> R.string.obd_g_oil_temp
        Gauge.MAF -> R.string.obd_g_maf
        Gauge.TIMING -> R.string.obd_g_timing
        Gauge.STFT1 -> R.string.obd_g_stft1
        Gauge.LTFT1 -> R.string.obd_g_ltft1
        Gauge.STFT2 -> R.string.obd_g_stft2
        Gauge.LTFT2 -> R.string.obd_g_ltft2
        Gauge.LAMBDA -> R.string.obd_g_lambda
        Gauge.FUEL_RATE -> R.string.obd_g_fuel_rate
        Gauge.FUEL_RAIL -> R.string.obd_g_fuel_rail
        Gauge.CATALYST -> R.string.obd_g_catalyst
        Gauge.EGR -> R.string.obd_g_egr
        Gauge.TORQUE -> R.string.obd_g_torque
        Gauge.HYBRID -> R.string.obd_g_hybrid
        Gauge.ETHANOL -> R.string.obd_g_ethanol
        Gauge.RUN_TIME -> R.string.obd_g_run_time
        Gauge.ODOMETER -> R.string.obd_g_odometer
        Gauge.COMPASS -> R.string.obd_g_compass
        else -> null
    }

    fun text(context: Context, gauge: Gauge): String =
        resource(gauge)?.let(context::getString) ?: GaugeCatalog.info(gauge)?.label ?: gauge.id
}
