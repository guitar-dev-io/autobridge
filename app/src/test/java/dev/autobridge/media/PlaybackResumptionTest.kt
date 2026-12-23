package dev.autobridge.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackResumptionTest {
    private val own = 10_123

    @Test fun `resumes only while media is allowed and Duo is not on the car`() {
        assertTrue(PlaybackResumption.isAllowed(duoActive = false, mediaAvailable = true))
        assertFalse(PlaybackResumption.isAllowed(duoActive = true, mediaAvailable = true))
        assertFalse(PlaybackResumption.isAllowed(duoActive = false, mediaAvailable = false))
    }

    @Test fun `the app's own screens do not start the radio`() {
        assertTrue(PlaybackResumption.isOwnScreen(own, own, isLegacy = false, isNotification = false))
    }

    @Test fun `hardware buttons do, under whichever identity they arrive`() {
        assertFalse(PlaybackResumption.isOwnScreen(own, own, isLegacy = false, isNotification = true))
        assertFalse(PlaybackResumption.isOwnScreen(own, own, isLegacy = true, isNotification = false))
        // Media3's stand-in for a button that started the service has no uid.
        assertFalse(PlaybackResumption.isOwnScreen(-1, own, isLegacy = false, isNotification = false))
        assertFalse(PlaybackResumption.isOwnScreen(1002, own, isLegacy = true, isNotification = false))
    }
}
