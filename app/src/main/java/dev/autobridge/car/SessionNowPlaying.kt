package dev.autobridge.car

import android.content.Context
import dev.autobridge.R
import dev.autobridge.bridge.BridgeSource
import dev.autobridge.bridge.BridgeStore
import dev.autobridge.bridge.EngineKind
import dev.autobridge.media.MediaPlaybackClient

/** The shared media session (TV, radio, playlists) as the home's Now Playing card draws it. */
internal object SessionNowPlaying {
    fun isActive(client: MediaPlaybackClient): Boolean {
        val player = client.player ?: return false
        return NowPlayingChoice.sessionActive(player.isPlaying, player.mediaItemCount, player.playbackState)
    }

    /** A live stream (no length) with no picture: the radio, as far as the card is concerned. */
    fun isLiveAudio(client: MediaPlaybackClient): Boolean {
        val player = client.player ?: return false
        return !client.hasVideo && (player.isCurrentMediaItemLive || player.duration <= 0L)
    }

    fun uri(client: MediaPlaybackClient): String? =
        client.currentIndex?.let { client.currentQueueUris().getOrNull(it) }?.takeIf { it.isNotBlank() }

    fun item(context: Context, client: MediaPlaybackClient): ContinueItem? {
        val player = client.player ?: return null
        val uri = uri(client).orEmpty()
        val title = client.currentTitle
            ?: uri.takeIf { it.isNotBlank() }?.let { BridgeSource(it).displayHost }
            ?: return null
        val source = BridgeSource(uri, title)
        // The station logo it was queued with counts too, so the radio shows its logo, not a globe.
        val artworkUri = (player.mediaMetadata.artworkUri?.toString() ?: client.currentArtworkUri)
            ?.takeIf { it.startsWith("http") }
        val artwork = HomeDashboardSource.artwork(uri).let { if (artworkUri != null) it.copy(thumbnailUrl = artworkUri) else it }
        val duration = player.duration.takeIf { it > 0L } ?: 0L
        val position = player.currentPosition.coerceAtLeast(0L)
        return ContinueItem(
            source = source,
            snapshot = BridgeStore.Snapshot(source, EngineKind.NATIVE, position, System.currentTimeMillis(), duration),
            title = title,
            sourceLabel = client.currentArtist
                ?: if (isLiveAudio(client)) context.getString(R.string.car_iptv_radio) else HomeDashboardSource.label(context, uri),
            artwork = artwork,
            positionMs = position,
            durationMs = duration
        )
    }
}
