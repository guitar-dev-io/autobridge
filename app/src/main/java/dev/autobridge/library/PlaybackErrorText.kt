package dev.autobridge.library

import androidx.media3.common.PlaybackException
import dev.autobridge.R

/** What to tell a person when a channel or video fails: what happened and what they can do. */
object PlaybackErrorText {
    /** The message for a [PlaybackException.errorCode]. The code itself goes to the log. */
    fun of(errorCode: Int): Int = when (errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> R.string.player_error_connection
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
        PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE -> R.string.player_error_unavailable
        // Media3 numbers its codes by family: 3xxx parsing, 4xxx decoding, 6xxx DRM.
        in 3000..3999 -> R.string.player_error_unavailable
        in 4000..4999 -> R.string.player_error_format
        in 6000..6999 -> R.string.player_error_protected
        else -> R.string.player_error_other
    }
}
