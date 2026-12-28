package dev.autobridge.speed

import android.os.SystemClock
import dev.autobridge.obd.Gauge
import dev.autobridge.obd.ObdConnection
import dev.autobridge.obd.Telemetry
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Speed from the OBD-II adapter the user has set up, read off the gauges' own connection: it never
 * connects by itself. The demo car's made-up speed is left out.
 */
class ObdSpeedSource : SpeedSource {
    override val origin: SpeedOrigin = SpeedOrigin.OBD

    private var job: Job? = null

    /** Always: the adapter may well connect after the first screen that shows a speed has opened. */
    override fun isAvailable(): Boolean = true

    override fun start(onSample: (SpeedSample) -> Unit) {
        stop()
        job = MainScope().launch {
            var lastMs = 0L
            combine(ObdConnection.telemetry, ObdConnection.state) { telemetry, state -> reading(telemetry, state.demo) }
                .collect { reading ->
                    // Every gauge's update comes through here; only a new speed is passed on.
                    if (reading == null || reading.atMs == lastMs) return@collect
                    lastMs = reading.atMs
                    onSample(SpeedSample(reading.value, SpeedOrigin.OBD, valid = true, timestampMs = reading.atMs))
                }
        }
    }

    override fun stop() {
        job?.cancel()
        job = null
    }

    internal companion object {
        fun reading(telemetry: Telemetry, demo: Boolean, nowMs: Long = SystemClock.elapsedRealtime()) =
            telemetry.readings[Gauge.SPEED]?.takeIf { !demo && it.value in 0f..400f && nowMs - it.atMs <= Telemetry.STALE_MS }
    }
}
