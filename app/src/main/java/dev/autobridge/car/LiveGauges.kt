package dev.autobridge.car

import android.content.Context
import android.os.SystemClock
import dev.autobridge.R
import dev.autobridge.obd.Gauge
import dev.autobridge.obd.GaugeFormat
import dev.autobridge.obd.GaugeLabels
import dev.autobridge.obd.GaugeSpec
import dev.autobridge.obd.ObdConnection
import dev.autobridge.obd.ObdPermissions
import dev.autobridge.obd.ObdSettings
import dev.autobridge.obd.ObdState
import dev.autobridge.obd.PhoneCompass
import dev.autobridge.obd.Zone

/**
 * The gauge page as it is right now: the adapter's readings, what is missing, and the worst alert,
 * ready for [renderer]. Shared by the car's gauge screen and the phone's navigation dashboard.
 */
internal class LiveGauges(private val context: Context) {
    val renderer = GaugeCarRenderer { gauge -> GaugeLabels.text(context, gauge) }

    /** Connects to the chosen adapter unless it already is, or there is none or no permission. */
    fun connect() {
        ObdSettings.applyProfile(context)
        if (ObdConnection.isRunning) return
        val adapter = ObdSettings.adapter(context) ?: return
        if (ObdPermissions.missing(context).isNotEmpty()) return
        ObdConnection.start(context, adapter, ObdSettings.profile(context), ObdConnection.AUTO_GIVE_UP_MS)
    }

    fun frame(page: Int, density: Float): GaugeCarRenderer.Frame {
        val now = SystemClock.elapsedRealtime()
        val telemetry = PhoneCompass.addTo(ObdConnection.telemetry.value)
        val imperial = ObdSettings.imperial(context)
        val state = ObdConnection.state.value
        // Read each frame: the pages are arranged on the phone while the car is showing them.
        val pages = ObdSettings.pages(context)
        val index = page.coerceIn(0, pages.size - 1)
        return GaugeCarRenderer.Frame(
            telemetry = telemetry,
            nowMs = now,
            imperial = imperial,
            page = pages[index],
            pageIndex = index,
            pageCount = pages.size,
            pageTitle = (if (state.demo) context.getString(R.string.obd_demo_badge) + " • " else "") + context.getString(R.string.car_gauges_page_n, (index + 1).toString(), pages.size.toString()),
            status = statusText(state),
            notice = if (state.demo || pages[index].gauges.all { it == Gauge.COMPASS }) null else notice(),
            alert = worstAlert(telemetry, now, imperial, pages),
            density = density,
            style = ObdSettings.style(context),
            look = HomeDashboardLook.current(),
        )
    }

    /** What stops the gauges from working, in words the driver can act on; null when nothing does. */
    private fun notice(): String? = when {
        ObdSettings.adapter(context) == null -> context.getString(R.string.car_gauges_pick_on_phone)
        ObdPermissions.missing(context).isNotEmpty() -> context.getString(R.string.car_gauges_allow_bluetooth)
        else -> null
    }

    private fun statusText(state: ObdState): String = when (state.status) {
        ObdState.Status.IDLE -> context.getString(if (state.message == ObdConnection.GAVE_UP) R.string.obd_status_gave_up else R.string.obd_status_idle)
        ObdState.Status.CONNECTING -> context.getString(R.string.obd_status_connecting)
        ObdState.Status.INITIALIZING -> context.getString(R.string.obd_status_init)
        ObdState.Status.LIVE -> context.getString(if (state.demo) R.string.obd_status_demo else R.string.obd_status_live)
        ObdState.Status.RETRYING -> context.getString(R.string.obd_status_retry, state.message.orEmpty())
    }

    /** The first reading in the danger zone, written like "Coolant 108 °C", or null. */
    private fun worstAlert(
        telemetry: dev.autobridge.obd.Telemetry,
        now: Long,
        imperial: Boolean,
        pages: List<dev.autobridge.obd.GaugePage>,
    ): String? {
        // Only what some page shows, so a warning is never about a gauge the driver cannot see. Speed
        // is left out: a speed limit is the driver's business, not an engine warning.
        val gauges: List<Gauge> = pages.flatMap { it.gauges }.distinct().filter { it != Gauge.SPEED }
        for (gauge in gauges) {
            val value = telemetry.value(gauge, now) ?: continue
            if (GaugeSpec.of(gauge).zone(value) != Zone.DANGER) continue
            val name = GaugeLabels.text(context, gauge)
            return "$name ${GaugeFormat.text(gauge, value, imperial)} ${GaugeFormat.unit(gauge, imperial)}"
        }
        return null
    }
}
