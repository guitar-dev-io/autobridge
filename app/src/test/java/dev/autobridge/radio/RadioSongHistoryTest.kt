package dev.autobridge.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioSongHistoryTest {
    private fun song(title: String, artist: String? = "A", station: String = "Cool 93", at: Long = 1L) =
        RadioSong(title, artist, station, at)

    @Test fun anIcyTitleBecomesArtistAndSong() {
        val heard = RadioSongHistory.songFrom("Cool 93", "Wanyai - Kham Wa Rak", 5L)!!
        assertEquals("Kham Wa Rak", heard.song)
        assertEquals("Wanyai", heard.artist)
        assertEquals("Cool 93", heard.station)
        assertEquals(5L, heard.heardAtMs)
        assertEquals("Wanyai – Kham Wa Rak", heard.display)
    }

    @Test fun theStationRepeatingItsNameIsNoSong() {
        assertNull(RadioSongHistory.songFrom("Cool 93", "COOL 93", 1L))
        assertNull(RadioSongHistory.songFrom("Cool 93", "  ", 1L))
        assertNull(RadioSongHistory.songFrom("Cool 93", null, 1L))
    }

    @Test fun noStationNameStillKeepsTheSong() {
        val heard = RadioSongHistory.songFrom(null, "Morning bulletin", 1L)!!
        assertEquals("Morning bulletin", heard.song)
        assertNull(heard.artist)
        assertEquals("", heard.station)
        assertEquals("Morning bulletin", heard.display)
    }

    @Test fun newestSongGoesFirst() {
        val history = RadioSongHistory.add(listOf(song("Old")), song("New"))
        assertEquals(listOf("New", "Old"), history.map { it.song })
    }

    @Test fun theSameSongRepeatedByTheStreamIsKeptOnce() {
        val history = listOf(song("Same", at = 1L))
        assertSame(history, RadioSongHistory.add(history, song("SAME", artist = "a", at = 9L)))
    }

    @Test fun theSameSongAfterAnotherIsHeardAgain() {
        val history = listOf(song("Other"), song("Same"))
        assertEquals(3, RadioSongHistory.add(history, song("Same")).size)
    }

    @Test fun theListIsCapped() {
        var history = emptyList<RadioSong>()
        repeat(10) { history = RadioSongHistory.add(history, song("S$it"), max = 4) }
        assertEquals(listOf("S9", "S8", "S7", "S6"), history.map { it.song })
    }

    @Test fun encodeAndDecodeRoundTrip() {
        val history = listOf(song("One", artist = null, at = 2L), song("Two", station = "", at = 3L))
        assertEquals(history, RadioSongHistory.decode(RadioSongHistory.encode(history)))
    }

    @Test fun aDamagedFileIsAnEmptyHistory() {
        assertTrue(RadioSongHistory.decode("not json").isEmpty())
        assertTrue(RadioSongHistory.decode(null).isEmpty())
        assertEquals(1, RadioSongHistory.decode("""[{"song":"Ok"},{"artist":"x"},7]""").size)
    }
}
