package dev.autobridge.navigation.route

import org.junit.Assert.assertEquals
import org.junit.Test

class TappedPlaceTest {
    private val at = GeoPoint(13.7, 100.6)

    @Test
    fun `the address is added after the name and says nothing twice`() {
        val known = Destination(at, "PTT, Fuel")
        assertEquals("PTT, Fuel, Sukhumvit Road, Bangkok", TappedPlace.withAddress(known, Destination(at, "PTT, Sukhumvit Road, Bangkok")).label)
    }

    @Test
    fun `without an address the place stays as it was`() {
        val known = Destination(at, "Fuel")
        assertEquals(known, TappedPlace.withAddress(known, null))
    }
}
