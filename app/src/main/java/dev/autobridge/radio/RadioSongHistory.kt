package dev.autobridge.radio

import org.json.JSONArray
import org.json.JSONObject

/** One song a radio stream named while it played: what the ICY `StreamTitle` said, and when. */
data class RadioSong(val song: String, val artist: String?, val station: String, val heardAtMs: Long) {
    /** "Artist – Song" when the stream named the artist, the song alone otherwise. */
    val display: String get() = if (artist.isNullOrBlank()) song else "$artist – $song"

    /** The same track on the same station, whatever case the stream sent it in. */
    fun sameAs(other: RadioSong): Boolean =
        song.equals(other.song, ignoreCase = true) &&
            artist.orEmpty().equals(other.artist.orEmpty(), ignoreCase = true) &&
            station.equals(other.station, ignoreCase = true)
}

/**
 * The list of recently heard radio songs, newest first.
 *
 * A Shoutcast/Icecast stream repeats its `StreamTitle` in every metadata block (every few seconds),
 * so a title equal to the newest entry is the same song still playing, not a new one. Pure, so it
 * is a JVM test; [RadioSongStore] only keeps the list on disk.
 */
object RadioSongHistory {
    const val MAX = 100

    /**
     * The song an ICY title names on [station], or null when it names none: a blank title, or the
     * station repeating its own name or slogan in place of a track.
     */
    fun songFrom(station: String?, icyTitle: String?, atMs: Long): RadioSong? {
        val stationName = station?.trim().orEmpty()
        val title = icyTitle?.trim().orEmpty()
        if (title.isBlank()) return null
        // With no station name, the parser would treat the title as the station; give it a
        // placeholder so the title is read as the song, and keep the stored station blank.
        val parsed = RadioNowPlaying.of(stationName.ifBlank { "\u0000" }, title, null)
        val song = parsed.song?.takeIf { it.isNotBlank() } ?: return null
        return RadioSong(song, parsed.artist?.takeIf { it.isNotBlank() }, stationName, atMs)
    }

    /** [history] with [heard] at the front, unless it is the song already at the front. */
    fun add(history: List<RadioSong>, heard: RadioSong, max: Int = MAX): List<RadioSong> {
        if (history.firstOrNull()?.sameAs(heard) == true) return history
        return (listOf(heard) + history).take(max)
    }

    fun encode(history: List<RadioSong>): String = JSONArray().apply {
        history.forEach { song ->
            put(JSONObject().apply {
                put("song", song.song)
                song.artist?.let { put("artist", it) }
                put("station", song.station)
                put("at", song.heardAtMs)
            })
        }
    }.toString()

    /** Whatever of [json] still reads as songs; a damaged file is an empty history, not a crash. */
    fun decode(json: String?): List<RadioSong> {
        if (json.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val song = item.optString("song").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            RadioSong(
                song = song,
                artist = item.optString("artist").takeIf { it.isNotBlank() },
                station = item.optString("station"),
                heardAtMs = item.optLong("at")
            )
        }
    }
}
