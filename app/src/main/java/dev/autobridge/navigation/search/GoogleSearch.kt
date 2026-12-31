package dev.autobridge.navigation.search

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.edit
import dev.autobridge.BuildConfig
import dev.autobridge.R
import dev.autobridge.core.crypto.SecretText
import dev.autobridge.i18n.AppLocale
import dev.autobridge.navigation.route.Destination
import dev.autobridge.navigation.route.GeoPoint
import dev.autobridge.design.ThemeHolder

/**
 * The two ways to Google that its terms leave open to an app with another map (docs/SEARCH.md):
 * Google's own components with the user's key, in a build that has them, or the Google Maps app,
 * from where a place is shared back.
 */
object GoogleSearch {
    private const val PREFS = "autobridge_google_places"
    private const val SCREEN = "dev.autobridge.googleplaces.GooglePlacesActivity"
    private const val MAPS = "com.google.android.apps.maps"

    /** How long Google lets a position of its own be kept. */
    private const val KEEP_MS = 30L * 24 * 60 * 60 * 1000

    /** The user's own API key; empty when there is none. */
    fun key(context: Context): String =
        prefs(context).getString("key", null)?.let { SecretText.decrypt(it) }.orEmpty()

    /** False when the phone cannot keep it safely. */
    fun setKey(context: Context, key: String): Boolean {
        val kept = if (key.isEmpty()) null else SecretText.encrypt(key) ?: return false
        prefs(context).edit { putString("key", kept) }
        return true
    }

    /** Opens Google with [query]; [request] is answered only by the search inside the app. */
    fun open(activity: Activity, query: String, here: GeoPoint?, request: Int) {
        val key = if (BuildConfig.GOOGLE_PLACES) key(activity) else ""
        if (key.isEmpty()) return handOver(activity, query)
        val intent = Intent().setClassName(activity, SCREEN)
            .putExtra("key", key).putExtra("query", query)
            .putExtra("language", AppLocale.rebase(activity).resources.configuration.locales[0].language)
            .putExtra("dark", !ThemeHolder.palette.isLight)
        // The region is enough to put near places first.
        here?.let { intent.putExtra("lat", Math.round(it.lat * 10) / 10.0).putExtra("lon", Math.round(it.lon * 10) / 10.0) }
        activity.startActivityForResult(intent, request)
    }

    /** Google's own page of [place], for what no open data has: reviews and photos. */
    fun show(activity: Activity, place: Destination) =
        handOver(activity, place.label.split(", ").take(4).joinToString(", "), shareBack = false)

    private fun handOver(activity: Activity, query: String, shareBack: Boolean = true) {
        val link = Uri.parse("https://www.google.com/maps/search/?api=1").buildUpon().appendQueryParameter("query", query.trim()).build()
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, link).setPackage(MAPS))
        } catch (missing: ActivityNotFoundException) {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, link))
            } catch (none: ActivityNotFoundException) {
                Toast.makeText(activity, R.string.search_google_missing, Toast.LENGTH_LONG).show()
                return
            }
        }
        if (shareBack) Toast.makeText(activity, R.string.search_google_share_back, Toast.LENGTH_LONG).show()
    }

    /** The place chosen there, called by what the user typed: Google's name for it stays with Google. */
    fun chosen(context: Context, query: String, data: Intent?): Destination? {
        val point = GeoPoint(data?.getDoubleExtra("lat", Double.NaN) ?: return null, data.getDoubleExtra("lon", Double.NaN))
        if (!point.isValid) return null
        val from = context.getString(R.string.search_google_chosen)
        val label = listOf(query.replace(",", " ").trim(), from).filter { it.isNotEmpty() }.joinToString(", ")
        return Destination(point, label, until = System.currentTimeMillis() + KEEP_MS)
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
