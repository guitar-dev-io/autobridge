package dev.autobridge.media

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes

/**
 * Builds the [MediaItem]s that go into the shared queue, so an item is the same whether the app
 * queued it ([MediaPlaybackClient]) or the session did on its own ([MediaPlaybackService] resuming
 * the last station).
 */
internal object PlaybackItems {
    /**
     * An item for an arbitrary source string via [MediaSourceResolver], with an explicit MIME type
     * for HLS/DASH so the right source is used even when the URL has no recognizable extension
     * (e.g. a manifest behind a query-only endpoint). Null when [uri] is unusable.
     *
     * [artwork] is kept only when it is an http(s) address.
     */
    fun of(uri: String, title: String? = null, artwork: String? = null): MediaItem? {
        val resolved = MediaSourceResolver.resolve(uri) ?: return null
        val builder = MediaItem.Builder().setUri(resolved.uri)
        when (resolved.type) {
            MediaSourceResolver.SourceType.HLS -> builder.setMimeType(MimeTypes.APPLICATION_M3U8)
            MediaSourceResolver.SourceType.DASH -> builder.setMimeType(MimeTypes.APPLICATION_MPD)
            MediaSourceResolver.SourceType.PROGRESSIVE,
            MediaSourceResolver.SourceType.LOCAL -> Unit
        }
        val name = title?.takeIf { it.isNotBlank() }
        val art = artwork?.trim()
            ?.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
        if (name != null || art != null) {
            val metadata = MediaMetadata.Builder()
            if (name != null) metadata.setTitle(name)
            if (art != null) metadata.setArtworkUri(Uri.parse(art))
            builder.setMediaMetadata(metadata.build())
        }
        return builder.build()
    }
}
