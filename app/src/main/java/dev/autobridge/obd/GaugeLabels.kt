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

    /** A dial style's name, the same on the phone's list and on the car. */
    fun text(context: Context, style: DialStyle): String = context.getString(
        when (style) {
            DialStyle.ARC -> R.string.obd_dial_arc
            DialStyle.RING -> R.string.obd_dial_ring
            DialStyle.NEEDLE -> R.string.obd_dial_needle
            DialStyle.DIGITAL -> R.string.obd_dial_digital
            DialStyle.SPORT -> R.string.obd_dial_sport
            DialStyle.SEGMENTS -> R.string.obd_dial_segments
            DialStyle.CLASSIC -> R.string.obd_dial_classic
            DialStyle.HALF -> R.string.obd_dial_half
            DialStyle.COLUMN -> R.string.obd_dial_column
        }
    )
}
