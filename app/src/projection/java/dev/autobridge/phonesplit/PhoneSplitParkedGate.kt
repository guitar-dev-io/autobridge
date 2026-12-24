package dev.autobridge.phonesplit

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.car.app.CarContext
import dev.autobridge.safety.ParkingStateStore.State
import dev.autobridge.safety.SpeedGate
import dev.autobridge.safety.SpeedPolicy
import dev.autobridge.speed.CarSpeedSource
import dev.autobridge.speed.GpsSpeedSource
import dev.autobridge.speed.SpeedOrigin
import dev.autobridge.speed.SpeedSample
import dev.autobridge.speed.SpeedSource

/** What the latest speed readings say about the car. Pure; the clock is the caller's. */
object PhoneSplitParked {
    /**
     * A reading older than this no longer says the car is standing still. The age the app's speed
     * display accepts; a source that skips a beat must not close the panes.
     */
    const val FRESH_MS = 5_000L

    /** A phone lying still is reported at a few tenths of a km/h; a car creeping is well above this. */
    const val GPS_PARKED_KMH = 1f

    /** The car's own speed decides while it is fresh, then the phone's GPS; with neither, unknown. */
    fun state(samples: Collection<SpeedSample>, nowMs: Long): State {
        val best = samples.filter { it.valid && nowMs - it.timestampMs in 0..FRESH_MS }
            .minByOrNull { it.origin.priority } ?: return State.UNKNOWN
        val state = SpeedPolicy.classify(best.kmh / 3.6f)
        return if (state == State.MOVING && best.origin == SpeedOrigin.GPS && best.kmh < GPS_PARKED_KMH) State.PARKED
        else state
    }
}

/**
 * Whether the car is really parked, from the car's speed or the phone's GPS.
 *
 * The app-wide [dev.autobridge.safety.ParkingStateStore] cannot answer that: every build of this
 * app feeds it a simulated PARKED (BuildConfig.DHU_TEST_MODE), so a mode that relied on it would
 * run while driving. This reads the speed sources for itself and only for itself: it publishes
 * nothing, so no other feature behaves differently.
 */
class PhoneSplitParkedGate(private val carContext: CarContext, private val onChanged: () -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val latest = HashMap<SpeedOrigin, SpeedSample>()
    private var sources: List<SpeedSource> = emptyList()

    var state = State.UNKNOWN
        private set

    private val expire = Runnable { update() }

    fun start() {
        stop()
        sources = listOf(CarSpeedSource(carContext), GpsSpeedSource(carContext))
        sources.filter { it.isAvailable() }.forEach { source ->
            source.start { sample ->
                latest[source.origin] = sample
                update()
            }
        }
    }

    fun stop() {
        sources.forEach { it.stop() }
        sources = emptyList()
        handler.removeCallbacks(expire)
        latest.clear()
        state = State.UNKNOWN
    }

    /** Asks for the car's speed on the phone, then starts over with what was granted. */
    fun requestPermission(onResult: (Boolean) -> Unit) {
        val permission = SpeedGate.CAR_SPEED_PERMISSION
        carContext.requestPermissions(listOf(permission), carContext.mainExecutor) { approved, _ ->
            if (sources.isNotEmpty()) start()
            onResult(permission in approved)
        }
    }

    private fun update() {
        val next = PhoneSplitParked.state(latest.values, SystemClock.elapsedRealtime())
        handler.removeCallbacks(expire)
        if (next != State.UNKNOWN) handler.postDelayed(expire, PhoneSplitParked.FRESH_MS + 1)
        if (next == state) return
        state = next
        onChanged()
    }
}
