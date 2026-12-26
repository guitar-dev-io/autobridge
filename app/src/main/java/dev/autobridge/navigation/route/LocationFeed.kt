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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The one GPS subscription for the map and the navigation session: registered while anything holds
 * it, removed when the last holder lets go. Main thread only.
 */
object LocationFeed {
    private val _fix = MutableStateFlow<LocationFix?>(null)
    val fix: StateFlow<LocationFix?> = _fix.asStateFlow()

    private var holders = 0
    private var listener: LocationListener? = null

    fun permitted(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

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
    }

    @SuppressLint("MissingPermission") // Checked by permitted().
    private fun start(context: Context) {
        if (listener != null || !permitted(context)) return
        val manager = context.getSystemService(LocationManager::class.java) ?: return
        val next = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                _fix.value = fixOf(location)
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
    }

    private fun fixOf(location: Location) = LocationFix(
        point = GeoPoint(location.latitude, location.longitude),
        accuracyM = location.accuracy.takeIf { location.hasAccuracy() },
        bearingDeg = location.bearing.takeIf { location.hasBearing() },
        speedMps = location.speed.takeIf { location.hasSpeed() },
        timeMs = SystemClock.elapsedRealtime()
    )
}
