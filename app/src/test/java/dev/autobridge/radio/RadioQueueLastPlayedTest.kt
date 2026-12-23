package dev.autobridge.radio

import dev.autobridge.iptv.IptvEntryType
import dev.autobridge.iptv.IptvHistoryStore
import dev.autobridge.iptv.IptvKind
import dev.autobridge.iptv.IptvPlayback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What a play button brings back when nothing is loaded: the newest station, recents around it. */
class RadioQueueLastPlayedTest {
    private fun item(url: String, playback: IptvPlayback = IptvPlayback.STREAM) = IptvHistoryStore.Item(
        sourceId = "radio-virtual",
        title = "Station $url",
        url = url,
        type = IptvEntryType.LIVE,
        kind = IptvKind.RADIO,
        playback = playback,
        logo = "$url/logo.png",
    )

    @Test fun `no history gives nothing to resume`() {
        assertNull(RadioQueue.lastPlayed(emptyList()) { false })
    }

    @Test fun `starts on the newest station with the others queued`() {
        val queue = requireNotNull(RadioQueue.lastPlayed(listOf(item("http://new"), item("http://old"))) { false })
        assertEquals(listOf("http://new", "http://old"), queue.stations.map { it.streamUrl })
        assertEquals(0, queue.startIndex)
        assertEquals("Station http://new", queue.stations[0].title)
        assertEquals("http://new/logo.png", queue.stations[0].logo)
    }

    @Test fun `a single station plays alone and keeps its logo`() {
        val queue = requireNotNull(RadioQueue.lastPlayed(listOf(item("http://only"))) { false })
        assertEquals(listOf("http://only/logo.png"), queue.stations.map { it.logo })
        assertEquals(0, queue.startIndex)
    }

    @Test fun `dead stations are left out but the last one played is kept`() {
        val recent = listOf(item("http://last"), item("http://dead"), item("http://ok"))
        val queue = requireNotNull(RadioQueue.lastPlayed(recent) { it != "http://ok" })
        assertEquals(listOf("http://last", "http://ok"), queue.stations.map { it.streamUrl })
    }

    @Test fun `entries that are not streams are skipped`() {
        val other = IptvPlayback.entries.first { it != IptvPlayback.STREAM }
        val queue = requireNotNull(RadioQueue.lastPlayed(listOf(item("http://page", other), item("http://a"))) { false })
        assertEquals(listOf("http://a"), queue.stations.map { it.streamUrl })
        assertNull(RadioQueue.lastPlayed(listOf(item("http://page", other))) { false })
    }
}
