package dev.autobridge.navigation.route

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

/**
 * Places the user saved on purpose (home, work, favorites) and, only while "keep recent
 * destinations" is on, the last few gone to. Kept on the phone; no positions driven are stored.
 */
object SavedPlaces {
    private const val PREFS = "autobridge_places"
    private const val MAX_RECENT = 10
    private const val MAX_FAVORITES = 30

    fun home(context: Context): Destination? = read(context, "home").firstOrNull()
    fun work(context: Context): Destination? = read(context, "work").firstOrNull()
    fun favorites(context: Context): List<Destination> = read(context, "favorites")
    fun recent(context: Context): List<Destination> = read(context, "recent")

    fun setHome(context: Context, place: Destination) = write(context, "home", listOf(place))
    fun setWork(context: Context, place: Destination) = write(context, "work", listOf(place))

    fun addFavorite(context: Context, place: Destination) =
        write(context, "favorites", (listOf(place) + favorites(context).filter { it.point != place.point }).take(MAX_FAVORITES))

    fun removeFavorite(context: Context, place: Destination) =
        write(context, "favorites", favorites(context).filter { it.point != place.point })

    fun used(context: Context, place: Destination) {
        if (!RouteSettings.current().saveRecent) return
        write(context, "recent", (listOf(place) + recent(context).filter { it.point != place.point }).take(MAX_RECENT))
    }

    fun clearRecent(context: Context) = write(context, "recent", emptyList())

    private fun read(context: Context, key: String): List<Destination> = runCatching {
        val list = JSONArray(prefs(context).getString(key, "[]"))
        (0 until list.length()).map {
            val item = list.getJSONObject(it)
            Destination(GeoPoint(item.getDouble("lat"), item.getDouble("lon")), item.getString("label"), item.optLong("until").takeIf { at -> at > 0 })
        }.filter { it.until == null || it.until!! > System.currentTimeMillis() }
    }.getOrDefault(emptyList())

    private fun write(context: Context, key: String, places: List<Destination>) {
        val list = JSONArray()
        places.forEach { list.put(JSONObject().put("lat", it.point.lat).put("lon", it.point.lon).put("label", it.label).putOpt("until", it.until)) }
        prefs(context).edit { putString(key, list.toString()) }
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
