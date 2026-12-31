package dev.autobridge.navigation.route

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

/** [sent]: chosen on the phone for a car that was not connected yet, rather than broken off. */
data class InterruptedTrip(val destination: Destination, val waypoints: List<Destination>, val sent: Boolean = false)

/**
 * Where the running trip is going, on the phone and only while it runs: stopping or arriving erases
 * it. No positions driven are stored.
 */
internal object TripMemory {
    private const val PREFS = "autobridge_trip_memory"
    private const val KEY = "trip"
    private const val MAX_AGE_MS = 4 * 60 * 60 * 1000L

    fun save(context: Context, destination: Destination, waypoints: List<Destination>, sent: Boolean = false) {
        val stops = JSONArray()
        waypoints.forEach { stops.put(json(it)) }
        val trip = JSONObject().put("to", json(destination)).put("stops", stops).put("sent", sent).toString()
        // Written when the trip changes, not with every position.
        if (prefs(context).getString(KEY, null) == trip) return
        prefs(context).edit { putString(KEY, trip).putLong("at", System.currentTimeMillis()) }
    }

    fun read(context: Context): InterruptedTrip? = runCatching {
        val stored = prefs(context).getString(KEY, null) ?: return null
        if (System.currentTimeMillis() - prefs(context).getLong("at", 0) > MAX_AGE_MS) {
            clear(context)
            return null
        }
        val trip = JSONObject(stored)
        val stops = trip.getJSONArray("stops")
        InterruptedTrip(place(trip.getJSONObject("to")), (0 until stops.length()).map { place(stops.getJSONObject(it)) },
            trip.optBoolean("sent"))
    }.getOrNull()

    fun clear(context: Context) = prefs(context).edit { clear() }

    private fun json(place: Destination) =
        JSONObject().put("lat", place.point.lat).put("lon", place.point.lon).put("label", place.label).putOpt("until", place.until)

    private fun place(json: JSONObject) =
        Destination(GeoPoint(json.getDouble("lat"), json.getDouble("lon")), json.getString("label"), json.optLong("until").takeIf { it > 0 })

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
