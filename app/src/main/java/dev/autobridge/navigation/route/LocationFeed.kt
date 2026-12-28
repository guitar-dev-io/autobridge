package dev.autobridge.navigation.route

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import dev.autobridge.diagnostics.FeatureGuard
import dev.autobridge.speed.ObdSpeedSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The one location subscription for the map and the navigation session: registered while anything
 * holds it, removed when the last holder lets go. GPS, with the network's rough position until GPS
 * answers or while it is silent. Where GPS falls silent on the way, [DeadReckoner] goes on from the
 * last position for as long as it can, and those are marked [LocationFix.estimated].
 * Main thread only.
 */
object LocationFeed {
    private val _fix = MutableStateFlow<LocationFix?>(null)
    val fix: StateFlow<LocationFix?> = _fix.asStateFlow()

    private val _held = MutableStateFlow(false)

    /** Whether anything is following the position now, and a better speed would be of use. */
    val held: StateFlow<Boolean> = _held.asStateFlow()

    private val chooser = FixChooser()
    private val filter = FixFilter()
    private val reckoner = DeadReckoner()
    private val switched = FlickerHold()
    private val handler = Handler(Looper.getMainLooper())
    private var sensors: MotionSensors? = null
    private var obd: ObdSpeedSource? = null
    private var carSpeedAtMs: Long? = null

    /** The last position given out was reckoned, and so may be the next. */
    private var reckoning = false
    private val tick = object : Runnable {
        override fun run() {
            reckon()
            handler.postDelayed(this, TICK_MS)
        }
    }
    private var holders = 0
    private var listener: LocationListener? = null

    fun permitted(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** False when location is switched off for the whole phone. */
    fun enabled(context: Context): Boolean {
        val manager = context.applicationContext.getSystemService(LocationManager::class.java) ?: return true
        val on = runCatching { LocationManagerCompat.isLocationEnabled(manager) }.getOrDefault(true)
        return switched.shown(on, SystemClock.elapsedRealtime())
    }

    /** Every call must be paired with a [release]. */
    fun acquire(context: Context) {
        holders++
        start(context.applicationContext)
    }

    /** Starts the subscription if it could not start before (permission granted since). */
    fun retry(context: Context) {
        if (holders > 0) start(context.applicationContext)
    }

    fun release(context: Context) {
        holders = (holders - 1).coerceAtLeast(0)
        if (holders > 0) return
        val manager = context.applicationContext.getSystemService(LocationManager::class.java)
        listener?.let { runCatching { manager.removeUpdates(it) } }
        listener = null
        // An old position must not be mistaken for the current one later.
        _fix.value = null
        chooser.reset()
        filter.reset()
        reckoner.reset()
        reckoning = false
        carSpeedAtMs = null
        handler.removeCallbacks(tick)
        sensors?.stop()
        sensors = null
        obd?.stop()
        obd = null
        _held.value = false
    }

    /** The route being guided along, so that a silent stretch follows its bends; null when off it. */
    fun follow(route: Route?, alongM: Double = 0.0, atMs: Long = 0L) = reckoner.follow(route, alongM, atMs)

    /** The car's own speed from Android Auto, which goes before an OBD adapter's. */
    fun onCarSpeed(mps: Float) {
        val now = SystemClock.elapsedRealtime()
        carSpeedAtMs = now
        reckoner.onCarSpeed(mps, now)
    }

    private fun take(read: LocationFix) {
        // The network's rough guess is no better than going on from a good position.
        if (!chooser.accept(read) || read.coarse && reckoning) return
        val next = filter.filter(read, _fix.value?.takeIf { reckoning }) ?: return
        reckoner.onFix(next)
        reckoning = false
        _fix.value = next
    }

    private fun reckon() {
        if (!RouteSettings.current().deadReckoning) {
            reckoning = false
            return
        }
        val now = FeatureGuard.run(FeatureGuard.Feature.MOTION) { reckoner.estimate(SystemClock.elapsedRealtime()) }
        reckoning = now != null
        if (now != null) _fix.value = now
    }

    private fun startReckoning(context: Context) {
        _held.value = true
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, TICK_MS)
        if (!RouteSettings.current().deadReckoning) return
        FeatureGuard.run(FeatureGuard.Feature.MOTION) { sensors = MotionSensors(context, reckoner).also { it.start() } }
        obd = ObdSpeedSource().also { source ->
            source.start { sample ->
                val car = carSpeedAtMs
                if (car == null || sample.timestampMs - car > CAR_FRESH_MS) reckoner.onCarSpeed(sample.kmh / 3.6f, sample.timestampMs)
            }
        }
    }

    @SuppressLint("MissingPermission") // Checked by permitted().
    private fun start(context: Context) {
        if (listener != null || !permitted(context)) return
        val manager = context.getSystemService(LocationManager::class.java) ?: return
        val next = object : LocationListener {
            override fun onLocationChanged(location: Location) = take(fixOf(location))

            @Deprecated("Deprecated in API 29, kept for older providers")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        runCatching {
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, next, Looper.getMainLooper())
            listener = next
        }.onFailure { Log.w("AutoBridgeRoute", "location updates refused", it) }
        if (listener != null) startReckoning(context)
        // Some phones and cars have no network provider; GPS alone is then enough.
        if (listener != null) runCatching {
            manager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, NETWORK_EVERY_MS, 0f, next, Looper.getMainLooper())
        }.onFailure { Log.i("AutoBridgeRoute", "no network position: ${it.message}") }
    }

    private fun fixOf(location: Location) = LocationFix(
        point = GeoPoint(location.latitude, location.longitude),
        accuracyM = location.accuracy.takeIf { location.hasAccuracy() },
        bearingDeg = location.bearing.takeIf { location.hasBearing() },
        speedMps = location.speed.takeIf { location.hasSpeed() },
        timeMs = measuredAt(location),
        coarse = location.provider == LocationManager.NETWORK_PROVIDER
    )

    /** When the position was true, not when it got here: a busy phone delivers them late. */
    private fun measuredAt(location: Location): Long {
        val now = SystemClock.elapsedRealtime()
        val at = location.elapsedRealtimeNanos / 1_000_000
        // A provider that does not fill it in, or gets it wrong.
        return if (at in now - LATEST_MS..now) at else now
    }

    private const val NETWORK_EVERY_MS = 5_000L
    private const val TICK_MS = 1_000L
    private const val CAR_FRESH_MS = 2_500L
    private const val LATEST_MS = 5_000L
}
