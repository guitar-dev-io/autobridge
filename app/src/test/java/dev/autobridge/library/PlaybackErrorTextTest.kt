package dev.autobridge.library

import androidx.media3.common.PlaybackException
import dev.autobridge.R
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackErrorTextTest {
    @Test fun eachKindOfFailureHasItsOwnAdvice() {
        assertEquals(R.string.player_error_connection, PlaybackErrorText.of(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertEquals(R.string.player_error_unavailable, PlaybackErrorText.of(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        assertEquals(R.string.player_error_unavailable, PlaybackErrorText.of(PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED))
        assertEquals(R.string.player_error_format, PlaybackErrorText.of(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
        assertEquals(R.string.player_error_protected, PlaybackErrorText.of(PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR))
        assertEquals(R.string.player_error_other, PlaybackErrorText.of(PlaybackException.ERROR_CODE_UNSPECIFIED))
    }
}
