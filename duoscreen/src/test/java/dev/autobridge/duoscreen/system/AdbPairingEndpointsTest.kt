package dev.autobridge.duoscreen.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdbPairingEndpointsTest {
    private val endpoints = AdbPairingEndpoints()

    @Test
    fun theNewestDialogGoesFirst() {
        endpoints.add("192.168.1.105", 44865)
        endpoints.add("192.168.1.105", 40507)
        assertEquals(40507, endpoints.takeNewest()?.port)
        assertEquals(44865, endpoints.takeNewest()?.port)
        assertNull(endpoints.takeNewest())
    }

    @Test
    fun aDialogAnnouncedAgainIsNotTriedTwice() {
        endpoints.add("192.168.1.105", 44865)
        endpoints.takeNewest()
        endpoints.add("192.168.1.105", 44865)
        assertNull(endpoints.takeNewest())
    }
}
