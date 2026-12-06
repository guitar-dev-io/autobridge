package dev.autobridge.radio

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/**
 * The songs radio streams have named, kept on disk so the list survives the app being closed.
 *
 * A song title is not a credential, so these are ordinary preferences, unlike the IPTV history.
 * [record] is called from the playback service each time Media3 reports an ICY `StreamTitle`;
 * the repeats every stream sends are dropped by [RadioSongHistory.add]. Listeners are called on
 * the main thread so an open list can repaint.
 */
object RadioSongStore {
    private const val PREFS_NAME = "autobridge_radio_songs"
    private const val KEY_SONGS = "songs"

    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun songs(context: Context): List<RadioSong> =
        RadioSongHistory.decode(prefs(context).getString(KEY_SONGS, null))

    /** Records what [icyTitle] names on [station]; a title that names no song is ignored. */
    fun record(context: Context, station: String?, icyTitle: String?, atMs: Long = System.currentTimeMillis()) {
        val heard = RadioSongHistory.songFrom(station, icyTitle, atMs) ?: return
        val before = songs(context)
        val after = RadioSongHistory.add(before, heard)
        if (after === before) return
        prefs(context).edit().putString(KEY_SONGS, RadioSongHistory.encode(after)).apply()
        notifyChanged()
    }

    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_SONGS).apply()
        notifyChanged()
    }

    fun addListener(listener: () -> Unit) { listeners += listener }

    fun removeListener(listener: () -> Unit) { listeners -= listener }

    private fun notifyChanged() {
        main.post { listeners.forEach { it() } }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
