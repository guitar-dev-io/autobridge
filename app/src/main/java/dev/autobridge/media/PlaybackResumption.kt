package dev.autobridge.media

import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaButtonReceiver
import androidx.media3.session.MediaSession
import dev.autobridge.car.DuoSessionState
import dev.autobridge.core.model.Feature
import dev.autobridge.core.policy.FeaturePolicy
import dev.autobridge.logging.StructuredLog
import dev.autobridge.radio.RadioQueue

/**
 * Play pressed outside the app (car stereo, steering wheel, headset) while nothing is loaded:
 * the station played last comes back, with the recent ones as the queue so Next/Previous step.
 *
 * Radio only. It is the one thing AutoBridge plays that is always worth hearing again; a video or a
 * TV channel would come back as sound with no picture.
 */
@OptIn(UnstableApi::class)
internal object PlaybackResumption {
    /** What to play, or null when there is nothing to resume or playing is not allowed now. */
    fun queue(context: Context): RadioQueue? {
        val allowed = isAllowed(DuoSessionState.isActive, FeaturePolicy.app.isAvailable(Feature.MEDIA))
        return if (allowed) RadioQueue.lastPlayed(context) else null
    }

    /** Duo Screen keeps the media session away from the car, so a button must not bring it up. */
    fun isAllowed(duoActive: Boolean, mediaAvailable: Boolean): Boolean = !duoActive && mediaAvailable

    /**
     * Whether the request came from one of the app's own screens. Their play buttons act on what
     * is loaded, and a video screen's must not start a radio station when its queue is empty.
     *
     * A hardware button can reach the session under this app's own name too, as the media
     * notification's controller or as a legacy one; neither is a screen.
     */
    fun isOwnScreen(uid: Int, ownUid: Int, isLegacy: Boolean, isNotification: Boolean): Boolean =
        uid == ownUid && !isLegacy && !isNotification

    /** [queue] as the session takes it. Null when no entry is usable. */
    fun toMediaItems(queue: RadioQueue, forPlayback: Boolean): MediaSession.MediaItemsWithStartPosition? {
        // Asked only what would play, the system wants that one item and not the whole queue.
        val stations = if (forPlayback) queue.stations else listOf(queue.stations[queue.startIndex])
        val items = stations.mapNotNull { PlaybackItems.of(it.streamUrl, it.title, it.logo) }
        // Every station has an address, so none is dropped and the start index still fits.
        if (items.size != stations.size) return null
        return MediaSession.MediaItemsWithStartPosition(items, if (forPlayback) queue.startIndex else 0, C.TIME_UNSET)
    }
}

/**
 * Receives a play button press when the media session is not running, and starts
 * [MediaPlaybackService] to resume playback.
 *
 * The service is started as a foreground service, which the system ends with a crash unless
 * playback follows. So it is started only when there is something to play.
 */
@OptIn(UnstableApi::class)
class ResumeMediaButtonReceiver : MediaButtonReceiver() {
    override fun shouldStartForegroundService(context: Context, intent: Intent): Boolean {
        val resumable = PlaybackResumption.queue(context) != null
        StructuredLog.i("MEDIA", "play button with no session: " + if (resumable) "resuming" else "nothing to resume")
        return resumable
    }
}
