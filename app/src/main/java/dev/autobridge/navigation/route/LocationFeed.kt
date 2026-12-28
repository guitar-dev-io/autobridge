package dev.autobridge.navigation.route

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The one location subscription for the map and the navigation session: registered while anything
 * holds it, removed when the last holder lets go. GPS, with the network's rough position until GPS
 * answers or while it is silent. Main thread only.
 */
object LocationFeed {
    private val _fix = MutableStateFlow<LocationFix?>(null)
    val fix: StateFlow<LocationFix?> = _fix.asStateFlow()

    private val chooser = FixChooser()
    private var holders = 0

    /** The last position the phone gave, kept while a simulated one is shown. */
    private var measured: LocationFix? = null

    /** The position of a simulated drive, shown in place of the phone's own; null when there is none. */
    var simulated: LocationFix? = null
        private set
    private var listener: LocationListener? = null

    fun permitted(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** False when location is switched off for the whole phone. */
    fun enabled(context: Context): Boolean {
        val manager = context.applicationContext.getSystemService(LocationManager::class.java) ?: return true
        return runCatching { LocationManagerCompat.isLocationEnabled(manager) }.getOrDefault(true)
    }

    /** Every map and widget then moves as it would on the road. Null gives the phone's position back. */
    fun simulate(fix: LocationFix?) {
        if (fix == null && simulated == null) return
        simulated = fix
        _fix.value = fix ?: measured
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
        measured = null
        _fix.value = simulated
        chooser.reset()
    }

    @SuppressLint("MissingPermission") // Checked by permitted().
    private fun start(context: Context) {
        if (listener != null || !permitted(context)) return
        val manager = context.getSystemService(LocationManager::class.java) ?: return
        val next = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                val next = fixOf(location)
                if (!chooser.accept(next)) return
                measured = next
                if (simulated == null) _fix.value = next
            }

            @Deprecated("Deprecated in API 29, kept for older providers")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        runCatching {
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, next, Looper.getMainLooper())
            listener = next
        }.onFailure { Log.w("AutoBridgeRoute", "location updates refused", it) }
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
        timeMs = SystemClock.elapsedRealtime(),
        coarse = location.provider == LocationManager.NETWORK_PROVIDER
    )

    private const val NETWORK_EVERY_MS = 5_000L
}
