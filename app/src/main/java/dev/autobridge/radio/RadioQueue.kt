package dev.autobridge.radio

import android.content.Context
import dev.autobridge.iptv.IptvChannelQueue
import dev.autobridge.iptv.IptvHealthStore
import dev.autobridge.iptv.IptvHistoryStore
import dev.autobridge.iptv.IptvKind
import dev.autobridge.iptv.IptvPlayback

/** The stations to load and the one to start from. Never empty. */
data class RadioQueue(val stations: List<RadioStation>, val startIndex: Int) {
    companion object {
        /**
         * The queue around [anchorItem]: its playable neighbours in [items], dead ones left out,
         * or [anchorStation] alone when there is nothing to step to. Each station keeps its logo,
         * so whatever shows the station playing (the phone's player, the car, the media card) can
         * draw it.
         */
        fun around(
            anchorStation: RadioStation,
            items: List<IptvHistoryStore.Item>,
            anchorItem: IptvHistoryStore.Item,
            isDead: (String) -> Boolean,
        ): RadioQueue {
            val channels = IptvChannelQueue.aroundItems(items, anchorItem, isDead)
                ?: return RadioQueue(listOf(anchorStation), 0)
            val logos = items.associate { it.url to it.logo }
            val stations = channels.channels.map { channel ->
                RadioStation(
                    RadioSourceType.INTERNET_RADIO, id = channel.url, title = channel.title,
                    streamUrl = channel.url, logo = logos[channel.url].orEmpty()
                )
            }
            return RadioQueue(stations, channels.startIndex)
        }

        /**
         * The station played last with the other [recent] ones around it (newest first), or null
         * when none was ever played.
         */
        fun lastPlayed(recent: List<IptvHistoryStore.Item>, isDead: (String) -> Boolean): RadioQueue? {
            val last = recent.firstOrNull { it.url.isNotBlank() && it.playback == IptvPlayback.STREAM } ?: return null
            return around(RadioRepository.RadioHistory.toRadioStation(last), recent, last, isDead)
        }

        /** [lastPlayed] from the stored history. */
        fun lastPlayed(context: Context): RadioQueue? =
            lastPlayed(IptvHistoryStore.recent(context, IptvKind.RADIO)) { IptvHealthStore.broken(it) != null }
    }
}
